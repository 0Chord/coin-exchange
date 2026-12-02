#!/usr/bin/env python3
"""Fixed-count and sustained local direct-Aeron 3+3 comparisons."""
import argparse
import hashlib
import json
import os
import shutil
from pathlib import Path
import subprocess
import time
import uuid

MAIN = 'com.exchange.core.api.trading.infrastructure.aeron.MarketOrderComparisonToolKt'
SERVICES = [f'{role}{i}' for role in ('funds', 'matching') for i in range(3)]
MARKET_KINDS = ('MARKET_BUY', 'MARKET_SELL')
LIMIT_IOC_KINDS = ('LIMIT_IOC_BUY', 'LIMIT_IOC_SELL')
LIMIT_FOK_KINDS = ('LIMIT_FOK_BUY', 'LIMIT_FOK_SELL', 'LIMIT_FOK_BUY_INSUFFICIENT')

def main():
    p = argparse.ArgumentParser()
    p.add_argument('--image', required=True)
    p.add_argument('--label', required=True)
    p.add_argument('--kind', choices=('GTC', 'GTC_SELL', *MARKET_KINDS, *LIMIT_IOC_KINDS, *LIMIT_FOK_KINDS, 'MIXED_LIMIT_BUY'), required=True)
    p.add_argument('--warmup-orders', type=int, default=2000)
    measurement = p.add_mutually_exclusive_group()
    measurement.add_argument('--measure-orders', type=int)
    measurement.add_argument('--duration-seconds', type=int, help='stop new publications at the measurement deadline')
    p.add_argument('--target-rate', type=int, default=0, help='timed maximum new orders per second, zero for saturation')
    p.add_argument('--root', type=Path, default=Path(__file__).resolve().parents[4])
    p.add_argument('--expected-funds-leader', type=int, default=1)
    p.add_argument('--expected-matching-leader', type=int, default=2)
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
    p.add_argument('--funds-heap-mib', type=int, choices=[256, 384], default=256)
    p.add_argument('--result-compression', action='store_true')
    p.add_argument('--compact-results', action='store_true')
    p.add_argument('--compact-market-batches', action='store_true')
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
    a = p.parse_args()
    timed = a.duration_seconds is not None
    if a.warmup_orders <= 0 or not 1 <= a.phase_timeout <= 120:
        p.error('warmup orders must be positive and phase timeout must be 1–120s')
    if timed and not 1 <= a.duration_seconds <= 3600:
        p.error('duration must be 1–3600s')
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
                options += ' -XX:+UseG1GC -XX:ActiveProcessorCount=8 -XX:ParallelGCThreads=8 -XX:ConcGCThreads=2'
            jvm_environment[service] = {'JAVA_TOOL_OPTIONS': options}
    override = out / 'override.json'
    override.write_text(json.dumps({'services': {
        s: {'command': [MAIN, 'node'],
            'cpus': a.client_cpus if s == 'client' else a.node_cpus,
            'shm_size': str(a.shm_mib) + 'm',
            **({'cpuset': a.cpu_set} if a.cpu_set else {}),
            **({'volumes': [{'type': 'bind', 'source': str(out / 'records' / s), 'target': '/records'}]}
               if a.records_storage == 'bind' and s != 'client' else {}),
            'environment': {
            'SPLIT_MODE': 'RESULT_SETTLEMENT_DEV', 'SPLIT_INPUT_CONTRACT_VERSION': '2',
            'SPLIT_TRANSFER_BATCH_ENABLED': 'true', 'EXCHANGE_ORDER_QUERY_SOURCE': 'archive',
            'SPLIT_MAX_FUNDS_DISPATCH_BYTES': '1048576', 'SPLIT_MAX_FUNDS_ACTIVE_BYTES': '1048576',
            'FUNDING_CONTROL_DIRECTORY': '/control',
            'SETTLEMENT_PROBE': str(a.settlement_probe).lower(),
            'COMPARISON_TIMEOUT_SECONDS': str(a.phase_timeout),
            'COMPARISON_ADMISSION_BATCH': str(a.admission_batch).lower(),
            'COMPARISON_BATCH_ADMISSION_REPLIES': str(a.batch_admission_replies).lower(),
            'COMPARISON_ADMISSION_SETTLEMENT_PROGRESS': str(a.admission_settlement_progress).lower(),
            'COMPARISON_PROGRESS_ONLY_WHEN_PENDING': str(a.progress_only_when_pending).lower(),
            'COMPARISON_PRODUCER_IDLE_BACKOFF': str(a.producer_idle_backoff).lower(),
            'SPLIT_RESULT_BATCH_COMPRESSION': str(a.result_compression).lower(),
            'SPLIT_COMPACT_RESULT_BATCH': str(a.compact_results).lower(),
            'SPLIT_COMPACT_MARKET_BATCHES': str(a.compact_market_batches).lower(),
            'SPLIT_DISPATCH_BATCH_COMPRESSION': str(a.dispatch_compression).lower(),
            'SPLIT_DIRECT_RESULT_READS': str(a.direct_result_reads).lower(),
            'SPLIT_RESULT_MAX_READ_ENTRIES': str(a.result_read_entries),
            'SPLIT_ORDER_MAX_READ_ENTRIES': str(a.order_read_entries),
            'SPLIT_ORDER_MAX_IN_FLIGHT_ENTRIES': str(a.order_in_flight_entries),
            'SPLIT_RESULT_MAX_IN_FLIGHT_ENTRIES': str(a.result_in_flight_entries),
            'SPLIT_FUNDS_FRAGMENT_LIMIT': str(a.funds_fragment_limit),
            **jvm_environment.get(s, {}),
        }} for s in SERVICES + ['client']
    }}))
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
                roles_ready = all(role == ('LEADER' if service in expected_leaders else 'FOLLOWER')
                                  for service, role in observed_roles.items())
                if storage_ready and roles_ready:
                    boots = tuple(runtimes[s]['bootId'] for s in SERVICES)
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
        first = [f'funds{a.expected_funds_leader}', f'matching{a.expected_matching_leader}']
        second = [next(s for s in SERVICES if s.startswith(role) and s not in first) for role in ('funds', 'matching')]
        run(compose + ['up', '-d', '--no-deps'] + first)
        time.sleep(4)
        run(compose + ['up', '-d', '--no-deps'] + second)
        time.sleep(1)
        run(compose + ['up', '-d', '--no-deps'] + [s for s in SERVICES if s not in first + second])
        runtime = wait_ready(first)
        leaders = {role: [s for s in SERVICES if s.startswith(role) and runtime[s]['clusterRole'] == 'LEADER'] for role in ('funds', 'matching')}
        assert leaders == {'funds': [first[0]], 'matching': [first[1]]}, leaders
        evidence['leadersBefore'] = leaders
        evidence['runtimeBefore'] = runtime
        ids = [run(compose + ['ps', '-q', s]).stdout.strip() for s in SERVICES]
        evidence['containersBefore'] = json.loads(run(['docker', 'inspect'] + ids).stdout)
        if timed:
            tool('timed-load', a.kind, str(a.warmup_orders), str(a.duration_seconds), str(a.target_rate),
                 str(a.pending_response_headroom),
                 timeout=a.duration_seconds + 2 * a.phase_timeout + 180)
        else:
            tool('load', a.kind, str(a.warmup_orders), str(a.measure_orders), timeout=300)
        result = json.loads((control / 'result.json').read_text())
        assert [phase['phase'] for phase in result['phases']] == ['warmup', 'measurement'], result
        assert result.get('progressOnlyWhenPending', False) == a.progress_only_when_pending, result
        if a.admission_settlement_progress:
            assert result['admissionSettlementProgress'], result
            assert all(phase['pushedProgressReplies'] > 0 for phase in result['phases'] if phase['admissionBatches'] > 0), result
        for phase, target in zip(result['phases'], [a.warmup_orders] if timed else [a.warmup_orders, a.measure_orders]):
            assert phase['finalAccepted'] == phase['finalSettled'] == target, phase
            assert phase['admissionLatency']['samples'] == phase['settlementLatency']['samples'] == target, phase
            assert phase['maxOutstanding'] <= 1024, phase
            assert 0 < phase['admissionSeconds'] <= phase['settlementSeconds'] < 120, phase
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
        evidence.update(result=result, states=states, runtimeAfter=after, financialInvariantPassed=True, success=True)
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
                      'financialInvariantPassed': True, 'cleanupVerified': True}, indent=2), flush=True)

if __name__ == '__main__':
    main()
