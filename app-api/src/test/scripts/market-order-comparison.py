#!/usr/bin/env python3
"""Fixed-count and sustained local direct-Aeron 3+3 comparisons."""
import argparse
from collections import Counter
import hashlib
import json
import math
import os
import shutil
from pathlib import Path
import subprocess
import time
import uuid

MAIN = 'com.exchange.core.api.trading.infrastructure.aeron.MarketOrderComparisonToolKt'
KAFKA_MAIN = 'com.exchange.core.api.trading.infrastructure.aeron.KafkaLedgerBenchmarkMainKt'
SERVICES = [f'{role}{i}' for role in ('funds', 'matching') for i in range(3)]
MARKET_KINDS = ('MARKET_BUY', 'MARKET_SELL')
LIMIT_IOC_KINDS = ('LIMIT_IOC_BUY', 'LIMIT_IOC_SELL')
LIMIT_FOK_KINDS = ('LIMIT_FOK_BUY', 'LIMIT_FOK_SELL', 'LIMIT_FOK_BUY_INSUFFICIENT')

def kafka_services(leader, leader_inspect, image, cpu_set, grouped_ledger_values=False, ledger_only_replay=False):
    node_env = dict(item.split('=', 1) for item in leader_inspect['Config']['Env'])
    mounts = [mount for mount in leader_inspect['Mounts'] if mount['Destination'] in ('/records', '/control')]
    assert len(mounts) == 2, mounts
    publisher_mounts = []
    for mount in mounts:
        source = mount['Source'] if mount['Type'] == 'bind' else leader + '-records'
        publisher_mounts.append({'type': mount['Type'], 'source': source, 'target': mount['Destination']})
    return {
        'kafka': {'image': 'apache/kafka:4.2.0', 'hostname': 'kafka', 'mem_limit': '1536m',
                  'networks': ['delivery'], **({'cpuset': cpu_set} if cpu_set else {}),
                  'volumes': [{'type': 'volume', 'source': 'kafka-records', 'target': '/var/lib/kafka/data'}],
                  'environment': {
                      'KAFKA_NODE_ID': '1', 'KAFKA_PROCESS_ROLES': 'broker,controller',
                      'KAFKA_LISTENERS': 'PLAINTEXT://:9092,CONTROLLER://:9093',
                      'KAFKA_ADVERTISED_LISTENERS': 'PLAINTEXT://kafka:9092',
                      'KAFKA_CONTROLLER_LISTENER_NAMES': 'CONTROLLER',
                      'KAFKA_LISTENER_SECURITY_PROTOCOL_MAP': 'PLAINTEXT:PLAINTEXT,CONTROLLER:PLAINTEXT',
                      'KAFKA_INTER_BROKER_LISTENER_NAME': 'PLAINTEXT',
                      'KAFKA_CONTROLLER_QUORUM_VOTERS': '1@kafka:9093',
                      'KAFKA_LOG_DIRS': '/var/lib/kafka/data', 'KAFKA_LOG_RETENTION_MS': '-1',
                      'KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR': '1',
                      'KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR': '1',
                      'KAFKA_TRANSACTION_STATE_LOG_MIN_ISR': '1',
                      'KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS': '0',
                      'KAFKA_HEAP_OPTS': '-Xms256m -Xmx512m',
                  }},
        'publisher': {'image': image, 'hostname': 'publisher', 'command': [KAFKA_MAIN], 'mem_limit': '768m',
                      'ipc': 'service:' + leader, 'networks': ['delivery'], 'volumes': publisher_mounts,
                      **({'cpuset': cpu_set} if cpu_set else {}),
                      'environment': {**node_env, 'KAFKA_BENCH_BOOTSTRAP_SERVERS': 'kafka:9092',
                                      'KAFKA_BENCH_FUNDS_MEMBER': leader[-1],
                                      'KAFKA_BENCH_GROUPED_LEDGER_VALUES': str(grouped_ledger_values).lower(),
                                      'KAFKA_BENCH_LEDGER_ONLY_REPLAY': str(ledger_only_replay).lower(),
                                      'JAVA_TOOL_OPTIONS': '-Xms128m -Xmx512m -XX:+UseG1GC -XX:ActiveProcessorCount=2'}},
    }

def verify_gtc_postings(report, result, expected):
    orders = sum(result['acceptedByUser'])
    fills = result['totalFills']
    assert report['transactionTypes'] == {'OPENING': len(result['acceptedByUser']) + 1,
                                          'RESERVE': orders + 1, 'SETTLEMENT': fills}, report
    postings = {account: amount for account, amount in report['accountPostings'].items()
                if amount and (account.startswith('USER:') or account.endswith(':FEE_REVENUE'))}
    expected_postings = {f'USER:{user}:{asset}:{bucket}': amount
                         for (user, asset), balance in expected.items()
                         for bucket, amount in zip(('AVAILABLE', 'HOLD'), balance) if amount}
    expected_postings['SYSTEM:USDT:FEE_REVENUE'] = 2 * fills
    assert postings == expected_postings, (postings, expected_postings)

def kafka_measurement(control, result):
    path = control / 'kafka-samples.jsonl'
    samples = []
    for line in path.read_text().splitlines(keepends=True):
        if line.endswith('\n'):
            samples.append(json.loads(line))
    assert samples, path
    assert all(old['epochMillis'] <= new['epochMillis'] and old['committedThrough'] <= new['committedThrough']
               for old, new in zip(samples, samples[1:])), samples[-2:]
    warmup, phase = result['phases']
    start = phase['startEpochMillis']
    end = start + phase['durationSeconds'] * 1000
    broker_snapshots = all('snapshotRequestedEpochMillis' in s for s in samples)

    def committed_at(epoch_millis):
        before = [s['committedThrough'] for s in samples if s['epochMillis'] <= epoch_millis]
        after = [s['committedThrough'] for s in samples
                 if s.get('snapshotRequestedEpochMillis', s['epochMillis']) >= epoch_millis]
        return (before[-1] if before else 0, after[0] if after else None)

    def percentile(field, quantile):
        counts = Counter()
        for before, after in zip(samples, samples[1:]):
            if (start <= before.get('latencySampledEpochMillis', before['epochMillis'])
                    and after.get('latencySampledEpochMillis', after['epochMillis']) <= end):
                counts.update({int(bucket): count for bucket, count in after.get(field, {}).items()})
        rank = math.ceil(sum(counts.values()) * quantile)
        cumulative = 0
        for bucket, count in sorted(counts.items()):
            cumulative += count
            if cumulative >= rank:
                return bucket / 1000
        return None

    def rate(previous, following, seconds):
        before_start, after_start = previous
        before_end, after_end = following
        return {'sampledSequencesPerSecond': (before_end - before_start) / seconds,
                'lowerSequencesPerSecond': max(0, before_end - after_start) / seconds
                if broker_snapshots and after_start is not None else None,
                'upperSequencesPerSecond': (after_end - before_start) / seconds
                if broker_snapshots and after_end is not None else None}

    # The GTC workload makes one opening per account, one maker reservation and two sequences per taker fill.
    initial_sequences = len(result['acceptedByUser']) + 2
    issued = warmup['finalSettled']
    observed = initial_sequences + 2 * issued
    minute_start = start
    minutes = []
    for minute in phase['minutes']:
        minute_end = minute_start + minute['seconds'] * 1000
        cursor = committed_at(minute_end)
        issued += minute['issued']
        observed += minute['accepted'] + minute['settled']
        upper_issued_through = initial_sequences + 2 * issued
        minutes.append({'minute': minute['minute'], 'engineObservedThrough': observed,
                        'committedThroughSampledBefore': cursor[0], 'committedThroughSampledAfter': cursor[1],
                        'unpublishedObservedEstimate': max(0, observed - cursor[0]),
                        'unpublishedLowerBound': max(0, observed - cursor[1])
                        if broker_snapshots and cursor[1] is not None else None,
                        'unpublishedUpperBound': max(0, upper_issued_through - cursor[0]) if broker_snapshots else None,
                        **rate(committed_at(minute_start), cursor, minute['seconds'])})
        minute_start = minute_end
    last_sample = samples[-1]
    return {'minutes': minutes, 'brokerVisibilitySnapshots': broker_snapshots,
            **rate(committed_at(start), committed_at(end), phase['durationSeconds']),
            'transactionP95Ms': percentile('transactionLatencyMicros', .95),
            'transactionP99Ms': percentile('transactionLatencyMicros', .99),
            'commitP95Ms': percentile('commitLatencyMicros', .95),
            'commitP99Ms': percentile('commitLatencyMicros', .99),
            'ownershipP95Ms': percentile('ownershipLatencyMicros', .95),
            'ownershipP99Ms': percentile('ownershipLatencyMicros', .99),
            'enqueueP95Ms': percentile('enqueueLatencyMicros', .95),
            'enqueueP99Ms': percentile('enqueueLatencyMicros', .99),
            'flushAckP95Ms': percentile('flushAckLatencyMicros', .95),
            'flushAckP99Ms': percentile('flushAckLatencyMicros', .99),
            'producerAcknowledgedKafkaRecords': last_sample.get('producerAcknowledgedKafkaRecords'),
            'producerAcknowledgedGroupedRecords': last_sample.get('producerAcknowledgedGroupedRecords'),
            'committedThroughLastSample': last_sample['committedThrough'],
            'ledgerPayloadBytes': last_sample.get('ledgerPayloadBytes'),
            'archiveMetrics': last_sample.get('archiveMetrics')}

def main():
    p = argparse.ArgumentParser()
    p.add_argument('--image', required=True)
    p.add_argument('--label', required=True)
    p.add_argument('--kind', choices=('GTC', 'GTC_SELL', *MARKET_KINDS, *LIMIT_IOC_KINDS, *LIMIT_FOK_KINDS, 'MIXED_LIMIT_BUY'), required=True)
    p.add_argument('--audit-policy-ledger', action='store_true',
                   help='replay the funds leader archive after timing and reconcile ledger postings with balances')
    p.add_argument('--policy-mode', choices=('static', 'published'),
                   help='verify equivalent static or signed policy settings with the direct timed GTC workload')
    p.add_argument('--warmup-orders', type=int, default=2000)
    measurement = p.add_mutually_exclusive_group()
    measurement.add_argument('--measure-orders', type=int)
    measurement.add_argument('--duration-seconds', type=int, help='stop new publications at the measurement deadline')
    p.add_argument('--target-rate', type=int, default=0, help='timed maximum new orders per second, zero for saturation')
    p.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[4])
    p.add_argument('--expected-funds-leader', type=int, default=1)
    p.add_argument('--expected-matching-leader', type=int, default=2)
    p.add_argument('--accept-elected-leaders', action='store_true',
                   help='require one stable leader per role without requiring specific member IDs')
    p.add_argument('--settlement-probe', action='store_true')
    p.add_argument('--admission-batch', action='store_true')
    p.add_argument('--batch-admission-replies', action='store_true')
    p.add_argument('--admission-settlement-progress', action='store_true')
    p.add_argument('--progress-only-when-pending', action='store_true',
                   help='poll settlement progress only while accepted orders await observation')
    p.add_argument('--producer-idle-backoff', action='store_true')
    p.add_argument('--pending-response-headroom', type=int, choices=[0, 128], default=0,
                   help='additional timed producer credits; funds pending limit stays 1024')
    p.add_argument('--historical-jvm-gc', action='store_true')
    p.add_argument('--engine-g1-threads', type=int, nargs=2, metavar=('PARALLEL', 'CONCURRENT'),
                   help='override the historical GC thread counts on the six engine JVMs')
    p.add_argument('--funds-heap-mib', type=int, choices=[256, 384], default=256)
    p.add_argument('--result-compression', action='store_true')
    p.add_argument('--compact-results', action='store_true')
    p.add_argument('--admission-wire-metrics', action='store_true',
                   help='measure successfully offered admission frames and payload bytes by width')
    p.add_argument('--compact-gtc-admission-64-capability', action='store_true',
                   help='configure the compatible admission protocol without selecting a client send width')
    p.add_argument('--compact-gtc-admission-64', action='store_true',
                   help='offer already-ready batches of 64 identical GTC intents in one fragment')
    p.add_argument('--compact-gtc-result-32', action='store_true',
                   help='encode existing 32-entry GTC settlement frames in the compact format')
    p.add_argument('--compact-market-batches', action='store_true')
    p.add_argument('--compact-limit-dispatch', action='store_true')
    p.add_argument('--dispatch-compression', action='store_true')
    p.add_argument('--direct-result-reads', action='store_true')
    p.add_argument('--result-read-entries', type=int, default=8)
    p.add_argument('--order-read-entries', type=int, default=64)
    p.add_argument('--order-in-flight-entries', type=int, default=64)
    p.add_argument('--result-in-flight-entries', type=int, default=8)
    p.add_argument('--funds-fragment-limit', type=int, choices=[10, 24], default=10)
    p.add_argument('--node-cpus', type=float, default=1.0)
    p.add_argument('--client-cpus', type=float, default=1.0)
    p.add_argument('--cpu-set')
    p.add_argument('--records-storage', choices=['volume','bind'], default='volume')
    p.add_argument('--shm-mib', type=int, choices=[256, 512, 640], default=512)
    p.add_argument('--phase-timeout', type=int, default=120)
    p.add_argument('--warmup-timeout', type=int, help='separate timeout for a fixed order count before timed measurement')
    p.add_argument('--kafka-publication', action='store_true', help='also publish committed GTC funds ledger to a disposable Kafka broker')
    p.add_argument('--kafka-cpu-set', help='VM CPUs for the Kafka broker and publisher')
    p.add_argument('--kafka-grouped-ledger-values', action='store_true',
                   help='pack one Archive frame into a Kafka record on disposable benchmark topics')
    p.add_argument('--kafka-ledger-only-replay', action='store_true',
                   help='replay only ledger facts in the disposable Kafka publisher')
    p.add_argument('--kafka-drain-timeout', type=int, default=600, help='seconds to await final Kafka read_committed audit')
    a = p.parse_args()
    timed = a.duration_seconds is not None
    if a.audit_policy_ledger and not a.policy_mode:
        p.error('archive ledger audit requires --policy-mode')
    if a.policy_mode and (not timed or a.kind != 'GTC' or a.kafka_publication):
        p.error('policy comparison requires direct timed GTC without Kafka')
    if a.warmup_timeout is not None and (not timed or not 1 <= a.warmup_timeout <= 600):
        p.error('warmup timeout requires timed measurement and 1–600s')
    warmup_timeout = a.warmup_timeout or a.phase_timeout
    if a.warmup_orders <= 0 or not 1 <= a.phase_timeout <= 120:
        p.error('warmup orders must be positive and phase timeout must be 1–120s')
    if timed and not 1 <= a.duration_seconds <= 3600:
        p.error('duration must be 1–3600s')
    if a.kafka_publication and (not timed or a.kind != 'GTC'):
        p.error('Kafka publication comparison requires timed GTC workload')
    if a.kafka_grouped_ledger_values and not a.kafka_publication:
        p.error('grouped ledger values require --kafka-publication')
    if a.kafka_ledger_only_replay and not a.kafka_publication:
        p.error('ledger-only replay requires --kafka-publication')
    if a.kafka_cpu_set and not a.kafka_publication:
        p.error('Kafka CPU placement requires --kafka-publication')
    if not 1 <= a.kafka_drain_timeout <= 3600:
        p.error('Kafka drain timeout must be 1–3600s')
    if not timed:
        a.measure_orders = 10000 if a.measure_orders is None else a.measure_orders
        if a.measure_orders <= 0:
            p.error('measure orders must be positive')
    if not 0 <= a.target_rate <= 1_000_000 or (a.target_rate and not timed):
        p.error('target rate must be 0–1,000,000 in timed mode')
    if a.kind == 'MIXED_LIMIT_BUY':
        if a.warmup_orders < 2 or (not timed and a.measure_orders < 2):
            p.error('mixed phases require at least two orders each')
        if timed and a.target_rate and a.duration_seconds * a.target_rate < 2:
            p.error('mixed measurement needs room for both order conditions')
    if a.batch_admission_replies and not a.admission_batch:
        p.error('batched admission replies require --admission-batch')
    if a.admission_settlement_progress and not a.batch_admission_replies:
        p.error('settlement progress requires --batch-admission-replies')
    if a.pending_response_headroom and not timed:
        p.error('pending response headroom requires timed measurement')
    if a.settlement_probe and a.compact_results:
        p.error('the settlement probe supports standard result frames; omit --compact-results')
    if a.compact_gtc_admission_64 and not a.compact_gtc_admission_64_capability:
        p.error('64-row sender requires the compatible cluster protocol')
    if a.compact_gtc_admission_64 and (a.kind not in ('GTC', 'GTC_SELL') or not a.admission_settlement_progress):
        p.error('64-row GTC admission requires GTC with batched settlement progress replies')
    if a.compact_gtc_result_32 and not a.compact_results:
        p.error('compact 32-entry GTC results require --compact-results')
    if a.compact_market_batches and not a.compact_results:
        p.error('compact market results require --compact-results')
    if a.kind in MARKET_KINDS and a.admission_batch and not a.compact_market_batches:
        p.error('market admission batches require --compact-market-batches')
    if a.admission_settlement_progress and a.kind == 'MIXED_LIMIT_BUY':
        p.error('mixed GTC and IOC orders do not share admission batches')
    if a.admission_settlement_progress and a.kind in LIMIT_IOC_KINDS and not a.compact_results:
        p.error('IOC admission settlement progress requires --compact-results')
    max_read_entries = 96 if a.compact_results else 64
    if not (1 <= a.result_read_entries <= max_read_entries and 1 <= a.result_in_flight_entries <= 1024):
        p.error('result limits exceed the supported window')
    if not 1 <= a.order_in_flight_entries <= 1024:
        p.error('order credit exceeds the supported window')
    if not 1 <= a.order_read_entries <= 256:
        p.error('order read entries must be 1–256')
    if a.node_cpus < 0 or a.client_cpus <= 0:
        p.error('node CPU quota must be nonnegative, client quota must be positive')
    if a.engine_g1_threads and (not a.historical_jvm_gc or min(a.engine_g1_threads) < 1):
        p.error('positive engine G1 thread counts require --historical-jvm-gc')
    if a.expected_funds_leader not in range(3) or a.expected_matching_leader not in range(3):
        p.error('expected leader member IDs must be 0, 1 or 2')
    root = a.root.resolve()
    project = 'market226' + uuid.uuid4().hex[:10]
    out = root / 'app-api/build/reports/market-order-comparison' / a.label / (a.kind.lower() + '-' + project)
    control = out / 'control'
    control.mkdir(parents=True)
    if a.records_storage == 'bind':
        for service in SERVICES:
            (out / 'records' / service).mkdir(parents=True)
    env = os.environ.copy()
    env.update(SPLIT_IMAGE=a.image, SPLIT_RUN_ID=project, SPLIT_CONTROL_DIRECTORY=str(control))
    jvm_environment = {}
    for service in SERVICES + ['client']:
        heap_mib = a.funds_heap_mib if service.startswith('funds') else 256
        if a.historical_jvm_gc or heap_mib != 256:
            options = f'-Xms64m -Xmx{heap_mib}m'
            if a.historical_jvm_gc:
                parallel, concurrent = a.engine_g1_threads if service in SERVICES and a.engine_g1_threads else (8, 2)
                options += (f' -XX:+UseG1GC -XX:ActiveProcessorCount=8'
                            f' -XX:ParallelGCThreads={parallel} -XX:ConcGCThreads={concurrent}')
            jvm_environment[service] = {'JAVA_TOOL_OPTIONS': options}
    override = out / 'override.json'
    override_settings = {'services': {
        s: {'command': [MAIN, 'node'],
            'cpus': a.client_cpus if s == 'client' else a.node_cpus,
            'shm_size': str(a.shm_mib) + 'm',
            **({'ipc': 'shareable'} if s == f'funds{a.expected_funds_leader}' or
               (a.accept_elected_leaders and s.startswith('funds')) else {}),
            **({'cpuset': a.cpu_set} if a.cpu_set else {}),
            **({'volumes': [{'type': 'bind', 'source': str(out / 'records' / s), 'target': '/records'}]}
               if a.records_storage == 'bind' and s != 'client' else {}),
            'environment': {
            'SPLIT_MODE': 'RESULT_SETTLEMENT_DEV', 'SPLIT_INPUT_CONTRACT_VERSION': '2',
            'SPLIT_TRANSFER_BATCH_ENABLED': 'true', 'EXCHANGE_ORDER_QUERY_SOURCE': 'archive',
            'SPLIT_MAX_FUNDS_DISPATCH_BYTES': '1048576', 'SPLIT_MAX_FUNDS_ACTIVE_BYTES': '1048576',
            'FUNDING_CONTROL_DIRECTORY': '/control',
            'SETTLEMENT_PROBE': str(a.settlement_probe).lower(),
            **({'COMPARISON_POLICY_MODE': a.policy_mode} if a.policy_mode else {}),
            'COMPARISON_TIMEOUT_SECONDS': str(a.phase_timeout),
            **({'COMPARISON_WARMUP_TIMEOUT_SECONDS': str(warmup_timeout)} if a.warmup_timeout else {}),
            'COMPARISON_ADMISSION_BATCH': str(a.admission_batch).lower(),
            'COMPARISON_BATCH_ADMISSION_REPLIES': str(a.batch_admission_replies).lower(),
            'COMPARISON_ADMISSION_SETTLEMENT_PROGRESS': str(a.admission_settlement_progress).lower(),
            'COMPARISON_PROGRESS_ONLY_WHEN_PENDING': str(a.progress_only_when_pending).lower(),
            'COMPARISON_PRODUCER_IDLE_BACKOFF': str(a.producer_idle_backoff).lower(),
            'SPLIT_RESULT_BATCH_COMPRESSION': str(a.result_compression).lower(),
            'SPLIT_COMPACT_RESULT_BATCH': str(a.compact_results).lower(),
            'SPLIT_COMPACT_GTC_RESULT_32': str(a.compact_gtc_result_32).lower(),
            'SPLIT_COMPACT_GTC_ADMISSION_64': str(a.compact_gtc_admission_64_capability).lower(),
            **({'COMPARISON_COMPACT_GTC_ADMISSION_64': str(a.compact_gtc_admission_64).lower()}
               if s == 'client' else {}),
            'COMPARISON_ADMISSION_WIRE_METRICS': str(a.admission_wire_metrics).lower(),
            'SPLIT_COMPACT_MARKET_BATCHES': str(a.compact_market_batches).lower(),
            'SPLIT_COMPACT_LIMIT_DISPATCH': str(a.compact_limit_dispatch).lower(),
            'SPLIT_DISPATCH_BATCH_COMPRESSION': str(a.dispatch_compression).lower(),
            'SPLIT_DIRECT_RESULT_READS': str(a.direct_result_reads).lower(),
            'SPLIT_RESULT_MAX_READ_ENTRIES': str(a.result_read_entries),
            'SPLIT_ORDER_MAX_READ_ENTRIES': str(a.order_read_entries),
            'SPLIT_ORDER_MAX_IN_FLIGHT_ENTRIES': str(a.order_in_flight_entries),
            'SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES': str(a.result_in_flight_entries),
            'SPLIT_FUNDS_FRAGMENT_LIMIT': str(a.funds_fragment_limit),
            **jvm_environment.get(s, {}),
        }} for s in SERVICES + ['client']
    }}
    override.write_text(json.dumps(override_settings))
    compose = ['docker', 'compose', '-p', project, '-f', str(root / 'app-api/src/test/docker/aeron-order-delivery/compose.yml'), '-f', str(override)]
    command_count = 0
    def run(cmd, timeout=120, must=True):
        nonlocal command_count
        command_count += 1
        try:
            result = subprocess.run(cmd, env=env, cwd=root, text=True, capture_output=True, timeout=timeout)
        except subprocess.TimeoutExpired as e:
            def decoded(v):
                return v.decode(errors='replace') if isinstance(v, bytes) else (v or '')
            result = subprocess.CompletedProcess(cmd, 124, decoded(e.stdout), decoded(e.stderr) + '\ncommand timed out')
        except OSError as e:
            result = subprocess.CompletedProcess(cmd, 125, '', str(e))
        (out / f'command-{command_count:03d}.json').write_text(json.dumps({'command': cmd, 'returncode': result.returncode, 'stdout': result.stdout, 'stderr': result.stderr}, indent=2))
        if must and result.returncode:
            raise RuntimeError(f'command failed {cmd}: {result.stderr[-4000:]} {result.stdout[-4000:]}')
        return result
    def tool(*args, timeout=120):
        return run(compose + ['run', '--rm', '-T', '--no-deps', 'client', MAIN] + list(args), timeout)
    def wait_kafka_file(name, timeout):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            file = control / name
            if file.is_file():
                return file
            status = run(compose + ['ps', '-a', '--format', 'json', 'kafka', 'publisher'], must=False)
            if file.is_file():
                return file
            if status.returncode == 0:
                states = [json.loads(line) for line in status.stdout.splitlines() if line.strip()]
                if any(state.get('State') in ('exited', 'dead') for state in states):
                    raise RuntimeError('Kafka comparison service exited: ' + status.stdout)
            time.sleep(1)
        raise RuntimeError(f'{name} did not arrive within {timeout}s')
    def wait_ready(expected_leaders):
        deadline = time.monotonic() + 100
        ready_since = None
        ready_boots = None
        observed_roles = {}
        while time.monotonic() < deadline:
            status = run(compose + ['ps', '-a', '--format', 'json'], must=False)
            if status.returncode == 0:
                for row in status.stdout.splitlines():
                    if row.strip():
                        state = json.loads(row)
                        if state.get('Service') in SERVICES and state.get('State') in ('exited', 'dead'):
                            raise RuntimeError('node exited before readiness: ' + state.get('Service', '?'))
            try:
                runtimes = {s: json.loads((control / f'runtime-{s}.json').read_text()) for s in SERVICES}
                observed_roles = {s: runtime['clusterRole'] for s, runtime in runtimes.items()}
                storage_ready = all(r['storageLevels'] == [2, 2, 2] for r in runtimes.values())
                if a.accept_elected_leaders:
                    roles_ready = all(role in ('LEADER', 'FOLLOWER') for role in observed_roles.values()) and all(
                        sum(observed_roles[s] == 'LEADER' for s in SERVICES if s.startswith(role)) == 1
                        for role in ('funds', 'matching'))
                else:
                    roles_ready = all(role == ('LEADER' if service in expected_leaders else 'FOLLOWER')
                                      for service, role in observed_roles.items())
                if storage_ready and roles_ready:
                    boots = tuple((runtimes[s]['bootId'], observed_roles[s]) for s in SERVICES)
                    if ready_since is None or boots != ready_boots:
                        ready_since = time.monotonic()
                        ready_boots = boots
                    elif time.monotonic() - ready_since >= 1:
                        return runtimes
                else:
                    ready_since = None
            except (FileNotFoundError, json.JSONDecodeError):
                ready_since = None
            time.sleep(.25)
        raise RuntimeError(f'nodes did not become ready with leaders {expected_leaders}: {observed_roles}')
    evidence = {'workingTreeHarnessSourceSha256': hashlib.sha256((root / 'app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/MarketOrderComparisonTool.kt').read_bytes()).hexdigest(), 'runnerSha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(), 'label': a.label, 'kind': a.kind, 'project': project, 'startedUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()), 'reportDirectory': str(out)}
    evidence['parameters'] = {k: str(v) if isinstance(v, Path) else v for k, v in vars(a).items()}
    try:
        evidence['host'] = run(['sysctl', '-n', 'hw.model', 'hw.ncpu', 'hw.memsize']).stdout.strip().splitlines()
        evidence['dockerInfo'] = json.loads(run(['docker', 'info', '--format', '{{json .}}']).stdout)
        evidence['image'] = json.loads(run(['docker', 'image', 'inspect', a.image]).stdout)[0]
        tool('setup')
        if a.policy_mode == 'published':
            public_key = (control / 'policy-public.key').read_text()
            for service in override_settings['services'].values():
                service['environment']['TRADING_POLICY_PUBLIC_KEY'] = public_key
            override.write_text(json.dumps(override_settings))
        first = [f'funds{a.expected_funds_leader}', f'matching{a.expected_matching_leader}']
        second = [next(s for s in SERVICES if s.startswith(role) and s not in first) for role in ('funds', 'matching')]
        run(compose + ['up', '-d', '--no-deps'] + first)
        time.sleep(4)
        run(compose + ['up', '-d', '--no-deps'] + second)
        time.sleep(1)
        run(compose + ['up', '-d', '--no-deps'] + [s for s in SERVICES if s not in first + second])
        runtime = wait_ready(first)
        leaders = {role: [s for s in SERVICES if s.startswith(role) and runtime[s]['clusterRole'] == 'LEADER'] for role in ('funds', 'matching')}
        if not a.accept_elected_leaders:
            assert leaders == {'funds': [first[0]], 'matching': [first[1]]}, leaders
        evidence['leadersBefore'] = leaders
        evidence['runtimeBefore'] = runtime
        ids = [run(compose + ['ps', '-q', s]).stdout.strip() for s in SERVICES]
        evidence['containersBefore'] = json.loads(run(['docker', 'inspect'] + ids).stdout)
        if a.kafka_publication:
            leader = leaders['funds'][0]
            leader_inspect = evidence['containersBefore'][SERVICES.index(leader)]
            kafka_cpu_set = a.kafka_cpu_set or a.cpu_set
            override_settings['services'].update(
                kafka_services(leader, leader_inspect, a.image, kafka_cpu_set,
                               a.kafka_grouped_ledger_values, a.kafka_ledger_only_replay))
            override_settings['volumes'] = {'kafka-records': {}}
            override.write_text(json.dumps(override_settings))
            run(compose + ['up', '-d', '--no-deps', 'kafka', 'publisher'])
            wait_kafka_file('kafka-ready', 90)
        if timed:
            tool('timed-load', a.kind, str(a.warmup_orders), str(a.duration_seconds), str(a.target_rate),
                 str(a.pending_response_headroom),
                 timeout=a.duration_seconds + a.phase_timeout + warmup_timeout + 180)
        else:
            tool('load', a.kind, str(a.warmup_orders), str(a.measure_orders), timeout=300)
        result = json.loads((control / 'result.json').read_text())
        evidence['result'] = result
        assert [phase['phase'] for phase in result['phases']] == ['warmup', 'measurement'], result
        assert result.get('progressOnlyWhenPending', False) == a.progress_only_when_pending, result
        if timed and a.compact_gtc_admission_64 and not a.target_rate:
            assert result['phases'][1]['compactGtcAdmissionBatches'] > 0, result
        if a.admission_settlement_progress:
            assert result['admissionSettlementProgress'], result
            for phase in result['phases']:
                if phase['admissionBatches'] > 0:
                    if a.policy_mode == 'published':
                        # Stamped receipts can fall back to individual replies and explicit progress reads.
                        assert phase['pushedProgressReplies'] + phase['progressReplies'] > 0, phase
                    else:
                        assert phase['pushedProgressReplies'] > 0, phase
        for phase, target in zip(result['phases'], [a.warmup_orders] if timed else [a.warmup_orders, a.measure_orders]):
            assert phase['finalAccepted'] == phase['finalSettled'] == target, phase
            assert phase['admissionLatency']['samples'] == phase['settlementLatency']['samples'] == target, phase
            assert phase['maxOutstanding'] <= 1024, phase
            timeout = warmup_timeout if phase['phase'] == 'warmup' else a.phase_timeout
            assert 0 < phase['admissionSeconds'] <= phase['settlementSeconds'] < timeout, phase
        histograms = [phase[key] for phase in result['phases'] for key in ('admissionLatency', 'settlementLatency')]
        if timed:
            phase = result['phases'][1]
            issued = phase['issuedInWindow']
            admitted = phase['acceptedInWindow']
            settled = phase['settledInWindow']
            assert phase['durationSeconds'] == a.duration_seconds and phase['targetRate'] == a.target_rate, phase
            assert issued == phase['finalAccepted'] == phase['finalSettled'] and 0 <= settled <= admitted <= issued, phase
            producer_limit = 1024 + a.pending_response_headroom
            assert result['configuredFundsPendingLimit'] == 1024, result
            assert phase['pendingResponseHeadroom'] == a.pending_response_headroom, phase
            assert phase['producerOutstandingLimit'] == producer_limit, phase
            assert issued - settled <= producer_limit and phase['maxOutstanding'] <= producer_limit, phase
            assert phase['settledTps'] == settled / a.duration_seconds and phase['admissionTps'] == admitted / a.duration_seconds, phase
            assert phase['acceptedAfterWindow'] == issued - admitted and phase['settledAfterWindow'] == issued - settled, phase
            assert phase['admissionLatency']['samples'] == admitted and phase['settlementLatency']['samples'] == settled, phase
            assert phase['drainAdmissionLatency']['samples'] == issued - admitted, phase
            assert phase['drainSettlementLatency']['samples'] == issued - settled, phase
            minutes = phase['minutes']
            assert [m['seconds'] for m in minutes] == [min(60, a.duration_seconds - i) for i in range(0, a.duration_seconds, 60)], minutes
            assert [sum(m[key] for m in minutes) for key in ('issued', 'accepted', 'settled')] == [issued, admitted, settled], minutes
            if a.target_rate:
                assert issued <= a.duration_seconds * a.target_rate, phase
            assert result['replay']['originalReply'] in ('ACCEPTED', 'RETIRED_UNAVAILABLE'), result['replay']
            assert result['replay']['retiredReply'] == 'RETIRED_UNAVAILABLE', result['replay']
            histograms.extend(phase[key] for key in ('drainAdmissionLatency', 'drainSettlementLatency'))
        assert all(histogram.get('overflowSamples', 0) == 0 for histogram in histograms), histograms
        evidence['histogramOverflowExcludedByPhaseDuration'] = not timed
        evidence['histogramOverflowSamples'] = sum(histogram.get('overflowSamples', 0) for histogram in histograms)
        states = {s: json.loads((control / f'checkpoint-{s}.json').read_text()) for s in SERVICES}
        capture_token = (control / 'capture-request').read_text()
        assert all(states[s]['token'] == capture_token and states[s]['clusterRole'] == runtime[s]['clusterRole'] for s in SERVICES), states
        fills = result['totalFills']
        orders = sum(result['acceptedByUser'])
        assert orders == sum(phase['finalSettled'] for phase in result['phases']), result
        if a.policy_mode:
            assert result['policyMode'] == a.policy_mode and result['verifiedReceipts'] == orders + 1, result
            published = a.policy_mode == 'published'
            release = result['releaseHash']
            if published:
                assert isinstance(release, str) and len(release) == 64
            else:
                assert release is None
            if a.admission_batch and not a.target_rate:
                assert result['phases'][1]['admissionBatches'] > 0, result
            funds = [state for name, state in states.items() if name.startswith('funds')]
            assert len(funds) == 3
            for state in funds:
                assert state['policyVersion'] == (1 if published else None), state
                assert state['makerReleaseHash'] == state['releaseHash'] == release, state
            assert all(state['resultFrameCounts'] == funds[0]['resultFrameCounts'] for state in funds), funds
        insufficient = a.kind == 'LIMIT_FOK_BUY_INSUFFICIENT'
        assert fills == (0 if insufficient else orders), result
        if a.kind in LIMIT_FOK_KINDS and a.admission_batch and timed and not a.target_rate:
            assert result['phases'][1]['admissionBatches'] > 0, result
        qty = result['makerQuantity']
        initial = result['takerOpening']
        sell = a.kind in ('MARKET_SELL', 'GTC_SELL', 'LIMIT_IOC_SELL', 'LIMIT_FOK_SELL')
        ioc_accepted = result['limitIocAccepted']
        assert ioc_accepted == sum(phase['limitIocAccepted'] for phase in result['phases']), result
        if a.kind in LIMIT_IOC_KINDS:
            assert ioc_accepted == fills, result
        elif a.kind == 'MIXED_LIMIT_BUY':
            for phase in result['phases']:
                assert 0 < phase['limitIocAccepted'] < phase['finalSettled'], phase
            assert ioc_accepted == sum(result['acceptedByUser'][1::2]), result
        else:
            assert ioc_accepted == 0, result
        # The opening GTC maker rests; FOK produces a terminal event even when it fills zero.
        terminal_events = orders if a.kind in (*MARKET_KINDS, *LIMIT_FOK_KINDS) else ioc_accepted
        last_engine_sequence = 1 + fills + terminal_events
        expected = {}
        for i, count in enumerate(result['acceptedByUser']):
            filled = 0 if insufficient else count
            expected[(f'taker{i}', 'BTC')] = (initial - filled, 0) if sell else (filled, 0)
            expected[(f'taker{i}', 'USDT')] = (99 * filled, 0) if sell else (initial - 101 * filled, 0)
        expected[('maker', 'BTC')] = (fills, 0) if sell else (0, qty - fills)
        expected[('maker', 'USDT')] = (0, 101 * (qty - fills)) if sell else (99 * fills, 0)
        if insufficient:
            assert qty == 2 and result['quantityPerOrder'] == 3, result
            expected[('maker', 'BTC')] = (initial - qty, qty)
        for s, state in states.items():
            if s.startswith('funds'):
                actual = {(r['user'], r['asset']): (r['available'], r['hold']) for r in state['balances']}
                assert actual == expected, (s, actual, expected)
                assert int(state['feeRevenue'].get('USDT', 0)) == 2 * fills, state
                assert state['lastAdmission'] == state['settledThrough'] == state['executedThrough'] == orders + 1, state
                assert state['pending'] == state['dispatchEntries'] == 0 and state['activeOrders'] == 1, state
                if insufficient or not a.compact_results:
                    assert state['compactFokResultBatches'] == 0, state
                elif (a.kind in LIMIT_FOK_KINDS and timed and not a.target_rate
                      and min(a.result_read_entries, a.result_in_flight_entries) >= 64):
                    assert state['compactFokResultBatches'] > 0, state
                for asset, total in state['assetTotals'].items():
                    observed = sum(r['available'] + r['hold'] for r in state['balances'] if r['asset'] == asset) + int(state['feeRevenue'].get(asset, 0))
                    assert observed == total, (s, asset, observed, total)
            else:
                assert state['orders'] == [{'side': 'BUY' if sell else 'SELL', 'remainingQuantity': qty - fills}], state
                assert state['appliedThrough'] == state['resultIssued'] == state['fundsSettledThrough'] == orders + 1, state
                assert state['resultEntries'] == 0 and state['lastEngineSequence'] == last_engine_sequence, state
        evidence['memoryCountersAfter'] = {s: run(['docker', 'exec', container, 'cat', '/sys/fs/cgroup/memory.current', '/sys/fs/cgroup/memory.peak']).stdout for s, container in zip(SERVICES, ids)}
        evidence['cpuCountersAfter'] = {s: run(['docker', 'exec', container, 'cat', '/sys/fs/cgroup/cpu.stat']).stdout for s, container in zip(SERVICES, ids)}
        after = {s: json.loads((control / f'runtime-{s}.json').read_text()) for s in SERVICES}
        assert all(after[s]['bootId'] == runtime[s]['bootId'] and after[s]['clusterRole'] == runtime[s]['clusterRole'] for s in SERVICES)
        evidence.update(states=states, runtimeAfter=after, financialInvariantPassed=True)
        if a.audit_policy_ledger:
            leader = leaders['funds'][0]
            log_position = states[leader]['logPosition']
            node = evidence['containersBefore'][SERVICES.index(leader)]
            node_env = dict(item.split('=', 1) for item in node['Config']['Env'])
            override_settings['services']['audit'] = {
                'image': a.image, 'command': [MAIN, 'audit-ledger', str(log_position)],
                'ipc': 'service:' + leader, 'networks': ['delivery'], 'volumes_from': [leader + ':ro'],
                'mem_limit': '768m',
                'environment': {**node_env, 'JAVA_TOOL_OPTIONS': '-Xms64m -Xmx384m -XX:ActiveProcessorCount=2'},
            }
            override.write_text(json.dumps(override_settings))
            started = time.monotonic()
            output = run(compose + ['run', '--rm', '-T', '--no-deps', 'audit'], timeout=3600)
            evidence['archiveAuditSeconds'] = time.monotonic() - started
            line, = [line for line in output.stdout.splitlines() if line.startswith('LEDGER_AUDIT ')]
            audit = json.loads(line.removeprefix('LEDGER_AUDIT '))
            evidence['archiveAudit'] = audit
            assert audit['logThrough'] == log_position, audit
            assert audit['ledgerThrough'] == len(result['acceptedByUser']) + 2 + 2 * fills, audit
            verify_gtc_postings(audit, result, expected)
            evidence['archiveAuditPassed'] = True
        if a.kafka_publication:
            # Give the publisher an exact terminal target only after the engine checks pass.
            expected_through = len(result['acceptedByUser']) + 2 + 2 * fills
            started_waiting = time.monotonic()
            try:
                target = control / 'kafka-done.tmp'
                target.write_text(str(expected_through))
                target.replace(control / 'kafka-done')
                report = json.loads(wait_kafka_file('kafka-report.json', a.kafka_drain_timeout).read_text())
                evidence['kafkaAudit'] = report
                assert report['verifiedThrough'] == report['committedThrough'] == report['positionThrough'] == expected_through, report
                assert report['ledgerRecords'] == expected_through, report
                verify_gtc_postings(report, result, expected)
                evidence['kafkaAuditPassed'] = True
                if 'caughtUpEpochMillis' in report:
                    measurement = result['phases'][1]
                    window_end = measurement['startEpochMillis'] + measurement['durationSeconds'] * 1000
                    evidence['kafkaDrainAfterWindowSeconds'] = max(0, report['caughtUpEpochMillis'] - window_end) / 1000
            finally:
                evidence['kafkaAuditWaitSeconds'] = time.monotonic() - started_waiting
                evidence['kafkaExpectedThrough'] = expected_through
                if (control / 'kafka-samples.jsonl').exists():
                    evidence['kafkaMeasurement'] = kafka_measurement(control, result)
        evidence['success'] = True
    except BaseException as e:
        evidence.update(success=False, error=repr(e))
        try:
            token = 'failure-' + uuid.uuid4().hex
            (control / 'diagnostic-capture-request').write_text(token)
            limit = time.monotonic() + 3
            while time.monotonic() < limit:
                saved = {}
                for service in SERVICES:
                    try:
                        state = json.loads((control / f'diagnostic-checkpoint-{service}.json').read_text())
                        if state.get('token') == token:
                            saved[service] = state
                    except (FileNotFoundError, json.JSONDecodeError):
                        pass
                if len(saved) == len(SERVICES):
                    break
                time.sleep(.05)
            evidence['failureStates'] = saved
        except Exception as capture_error:
            evidence['failureCaptureError'] = repr(capture_error)
        raise
    finally:
        cleanup_errors = []
        try:
            try:
                run(compose + ['logs', '--no-color', '--tail', '150'], timeout=20, must=False)
            except Exception as e:
                cleanup_errors.append('logs: ' + repr(e))
        finally:
            try:
                stopped = run(compose + ['down', '--volumes', '--remove-orphans', '--timeout', '15'], timeout=90, must=False)
                evidence['cleanupExitCode'] = stopped.returncode
                if stopped.returncode:
                    cleanup_errors.append('compose down returned ' + str(stopped.returncode))
            except Exception as e:
                cleanup_errors.append('compose down: ' + repr(e))
            finally:
                for key, command in [
                    ('containersRemaining', ['docker', 'ps', '-aq', '--filter', f'label=com.docker.compose.project={project}']),
                    ('volumesRemaining', ['docker', 'volume', 'ls', '-q', '--filter', f'label=com.docker.compose.project={project}']),
                ]:
                    try:
                        remaining = run(command, timeout=20, must=False)
                        evidence[key] = remaining.stdout.strip()
                        if remaining.returncode or evidence[key]:
                            cleanup_errors.append(key + ': ' + str(remaining.returncode) + ' ' + evidence[key])
                    except Exception as e:
                        cleanup_errors.append(key + ': ' + repr(e))
                if a.records_storage == 'bind' and evidence.get('containersRemaining') == '' and not cleanup_errors:
                    try:
                        records = out / 'records'
                        files = [f for f in records.rglob('*') if not f.is_symlink() and f.is_file()]
                        evidence['bindRecordsRemovedBytes'] = sum(f.stat().st_size for f in files)
                        # VirtioFS can keep unlinked Archive segments open after containers are removed.
                        # Release space from this run's segments while their paths still exist.
                        for segment in files:
                            if segment.suffix == '.rec':
                                with segment.open('r+b') as stream:
                                    stream.truncate(0)
                        shutil.rmtree(records)
                    except Exception as e:
                        cleanup_errors.append('bind record cleanup: ' + repr(e))
                evidence['cleanupErrors'] = cleanup_errors
                evidence['cleanupVerified'] = not cleanup_errors
                if cleanup_errors:
                    evidence['success'] = False
                (out / 'evidence.json').write_text(json.dumps(evidence, indent=2))
                print('Raw report: ' + str(out), flush=True)
    if not evidence.get('success') or not evidence.get('cleanupVerified'):
        raise RuntimeError('comparison or resource cleanup failed; see ' + str(out / 'evidence.json'))
    print(json.dumps({'report': str(out), 'kind': a.kind, 'measurement': result['phases'][1],
                      **({'kafka': evidence['kafkaMeasurement'], 'kafkaAudit': evidence['kafkaAudit']}
                         if a.kafka_publication else {}),
                      'financialInvariantPassed': True, 'cleanupVerified': True}, indent=2), flush=True)

if __name__ == '__main__':
    main()
