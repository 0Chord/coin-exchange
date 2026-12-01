#!/usr/bin/env python3
"""Local, fixed-count comparison of direct Aeron and the unchanged product HTTP WAS."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time
import urllib.error
import urllib.request
import uuid

MAIN = "com.exchange.core.api.trading.infrastructure.aeron.MarketOrderComparisonToolKt"
WAS_MAIN = "com.exchange.core.ExchangeCoreApplicationKt"
ENGINE_SERVICES = [f"{role}{i}" for role in ("funds", "matching") for i in range(3)]
POSTGRES_IMAGE = "postgres:16-alpine"
HAPROXY_IMAGE = "haproxy:3.2-alpine"
OUTSTANDING = 128


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def financial_check(result, states, warmup, measured):
    fills = warmup + measured
    assert result["kind"] == "GTC" and result["totalFills"] == fills, result
    assert len(result["acceptedByUser"]) == 16 and sum(result["acceptedByUser"]) == fills
    qty, initial = result["makerQuantity"], result["takerOpening"]
    expected = {}
    for i, count in enumerate(result["acceptedByUser"]):
        expected[(f"taker{i}", "BTC")] = (count, 0)
        expected[(f"taker{i}", "USDT")] = (initial - 101 * count, 0)
    expected[("maker", "BTC")] = (0, qty - fills)
    expected[("maker", "USDT")] = (99 * fills, 0)
    for service, state in states.items():
        if service.startswith("funds"):
            actual = {(row["user"], row["asset"]): (row["available"], row["hold"]) for row in state["balances"]}
            assert actual == expected, (service, actual, expected)
            assert int(state["feeRevenue"]["USDT"]) == 2 * fills, state
            assert state["lastAdmission"] == state["settledThrough"] == state["executedThrough"] == fills + 1, state
            assert state["pending"] == state["dispatchEntries"] == 0 and state["activeOrders"] == 1, state
            assert set(state["assetTotals"]) == {"BTC", "USDT"}, state
            for asset, total in state["assetTotals"].items():
                observed = sum(row["available"] + row["hold"] for row in state["balances"] if row["asset"] == asset)
                observed += int(state["feeRevenue"].get(asset, 0))
                assert observed == total, (service, asset, observed, total)
        else:
            assert state["orders"] == [{"side": "SELL", "remainingQuantity": qty - fills}], state
            assert state["appliedThrough"] == state["resultIssued"] == state["fundsSettledThrough"] == fills + 1, state
            assert state["resultEntries"] == 0, state


def load_check(result, case, warmup, measured, active_was):
    assert len(result["phases"]) == 2, result
    for phase, name, count in zip(result["phases"], ("warmup", "measurement"), (warmup, measured)):
        assert phase["phase"] == name and phase["orders"] == count, phase
        assert phase["finalAccepted"] == phase["finalSettled"] == count, phase
        assert phase["admissionLatency"]["samples"] == phase["settlementLatency"]["samples"] == count, phase
        # The histogram saturates at 120 s; both completion boundaries must fit it.
        assert 0 < phase["admissionSeconds"] < 120 and 0 < phase["settlementSeconds"] < 120, phase
        assert 0 < phase["maxOutstanding"] <= OUTSTANDING, phase
        if case != "direct":
            assert phase["uniqueOrderIds"] == count, phase
            assert phase["httpStatuses"].get("202") == count, phase
            assert set(phase["httpStatuses"]) <= {"202", "429", "503", "504", "TRANSPORT_ERROR"}, phase
            assert set(phase["routes"]) == set(active_was), phase
            assert all(phase["routes"][backend] > 0 for backend in active_was), phase
    if case != "direct":
        urls = {f"http://{backend}:8080" for backend in active_was}
        readiness = {row["backend"]: row for row in result["readiness"]}
        assert set(readiness) == urls | {"http://lb:8080"}, readiness
        assert all(row["ready"] and row["epoch"] == 1 for row in readiness.values()), readiness
        replays = result["replays"]
        assert len(replays) == len(urls) and {row["backend"] for row in replays} == urls, replays
        original = result["replayOriginal"]
        for replay in replays:
            assert replay["httpStatus"] == 202, replay
            for field in ("status", "userId", "channel", "epoch", "sequence", "orderId", "admissionSequence", "marketAdmissionSequence"):
                assert field in original and replay["receipt"][field] == original[field], (field, replay, original)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--image", required=True)
    parser.add_argument("--label", required=True)
    parser.add_argument("--case", required=True, choices=("direct", "lb1", "lb2"))
    parser.add_argument("--warmup-orders", type=int, default=2000)
    parser.add_argument("--measure-orders", type=int, default=10000)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[4])
    args = parser.parse_args()
    if min(args.warmup_orders, args.measure_orders) <= 0:
        parser.error("warmup and measurement counts must be positive")
    if (args.warmup_orders + args.measure_orders + 15) // 16 > 4096:
        parser.error("fixed cohort must fit the 4096 unacknowledged requests per user")
    if not args.label or any(char not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-" for char in args.label):
        parser.error("label may contain letters, numbers, hyphens and underscores")
    root = args.root.resolve()
    project = "wasscale226" + uuid.uuid4().hex[:10]
    out = root / "app-api/build/reports/was-scaleout-comparison" / args.label / (args.case + "-" + project)
    control = out / "control"
    control.mkdir(parents=True)
    summary_path = root / "engineering/results/was-scaleout-226" / (args.label + "-" + args.case + "-" + project + ".json")
    summary_path.parent.mkdir(parents=True, exist_ok=True)
    active_was = [] if args.case == "direct" else ["was1"] if args.case == "lb1" else ["was1", "was2"]
    extras = [] if args.case == "direct" else ["postgres"] + active_was + ["lb"]
    managed = ENGINE_SERVICES + extras
    env = os.environ.copy()
    env.update(SPLIT_IMAGE=args.image, SPLIT_RUN_ID=project, SPLIT_CONTROL_DIRECTORY=str(control))
    experiment_env = {
        "SPLIT_MODE": "RESULT_SETTLEMENT_DEV", "SPLIT_INPUT_CONTRACT_VERSION": "2",
        "SPLIT_TRANSFER_BATCH_ENABLED": "true", "EXCHANGE_ORDER_QUERY_SOURCE": "archive",
        "SPLIT_MAX_FUNDS_DISPATCH_BYTES": "1048576", "SPLIT_MAX_FUNDS_ACTIVE_BYTES": "1048576",
        "FUNDING_CONTROL_DIRECTORY": "/control",
    }
    services = {service: {"command": [MAIN, "node"], "environment": experiment_env} for service in ENGINE_SERVICES}
    services["client"] = {"cpus": 2.0, "pids_limit": 512, "environment": experiment_env}
    proxy_config = None
    if active_was:
        services["postgres"] = {
            "image": POSTGRES_IMAGE, "networks": ["delivery"], "cpus": 0.5,
            "mem_limit": "256m", "pids_limit": 128, "stop_grace_period": "15s",
            "environment": {"POSTGRES_DB": "exchange", "POSTGRES_USER": "exchange", "POSTGRES_PASSWORD": "exchange"},
            "logging": {"driver": "local", "options": {"max-size": "1m", "max-file": "2"}},
        }
        for service in active_was:
            services[service] = {
                "image": args.image, "hostname": service,
                "networks": {"delivery": {"aliases": [service + "-aeron"]}, "http": {}},
                "cpus": 1.0, "mem_limit": "768m", "shm_size": "256m", "pids_limit": 512,
                "stop_grace_period": "15s", "ports": ["127.0.0.1::8080"],
                # Product WAS uses only the production classpath; test entry points remain client/node-only.
                "entrypoint": ["java", "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED", "--add-opens=java.base/java.util.zip=ALL-UNNAMED", "-cp", "/app/classes:/app/lib/*"],
                "command": [WAS_MAIN],
                "environment": {
                    "JAVA_TOOL_OPTIONS": "-Xms128m -Xmx384m -XX:+UseG1GC", "SERVER_PORT": "8080",
                    "SPRING_DATASOURCE_URL": "jdbc:postgresql://postgres:5432/exchange",
                    "SPRING_DATASOURCE_USERNAME": "exchange", "SPRING_DATASOURCE_PASSWORD": "exchange",
                    "SPRING_THREADS_VIRTUAL_ENABLED": "false",
                    "EXCHANGE_ORDER_QUERY_FUNDS_LINEAGE_HIGH": "226", "EXCHANGE_ORDER_QUERY_FUNDS_LINEAGE_LOW": "1",
                    "EXCHANGE_ORDER_QUERY_SUPPORTED_MARKETS": "BTC-USDT", "EXCHANGE_ORDER_QUERY_SOURCE": "live",
                    "TRADING_GATEWAY_PROTECTION": "local", "TRADING_GATEWAY_RUN_ROOT": f"/dev/shm/{service}-{project}",
                    "TRADING_GATEWAY_INGRESS_ENDPOINTS": "0=funds0:19700,1=funds1:19700,2=funds2:19700",
                    "TRADING_GATEWAY_EGRESS_ENDPOINT": f"{service}-aeron:21710",
                },
                "logging": {"driver": "local", "options": {"max-size": "1m", "max-file": "2"}},
            }
        proxy_config = out / "haproxy.cfg"
        proxy_config.write_text("""global
    maxconn 4096
    nbthread 1

defaults
    mode http
    timeout connect 5s
    timeout client 60s
    timeout server 60s
    timeout http-keep-alive 60s
    option http-keep-alive

frontend trading
    bind :8080
    default_backend product_was

backend product_was
    balance roundrobin
    http-reuse always
    http-response set-header X-Benchmark-Backend %[srv_name]
""" + "".join(f"    server {service} {service}:8080 check inter 1s rise 1 fall 3\n" for service in active_was))
        services["lb"] = {
            "image": HAPROXY_IMAGE, "hostname": "lb", "networks": ["delivery", "http"],
            "cpus": 0.5, "mem_limit": "128m", "pids_limit": 128, "stop_grace_period": "15s",
            "ports": ["127.0.0.1::8080"],
            "volumes": [str(proxy_config) + ":/usr/local/etc/haproxy/haproxy.cfg:ro"],
            "command": ["haproxy", "-W", "-db", "-f", "/usr/local/etc/haproxy/haproxy.cfg"],
            "logging": {"driver": "local", "options": {"max-size": "1m", "max-file": "2"}},
        }
    override = out / "override.json"
    override.write_text(json.dumps({"services": services, "networks": {"http": {"driver": "bridge"}}}, indent=2))
    compose = ["docker", "compose", "-p", project, "-f", str(root / "app-api/src/test/docker/aeron-order-delivery/compose.yml"), "-f", str(override)]
    command_count = 0

    def run(command, timeout=120, must=True):
        nonlocal command_count
        command_count += 1
        started = time.monotonic()
        try:
            result = subprocess.run(command, env=env, cwd=root, text=True, capture_output=True, timeout=timeout)
        except subprocess.TimeoutExpired as error:
            def decoded(value):
                return value.decode(errors="replace") if isinstance(value, bytes) else (value or "")
            result = subprocess.CompletedProcess(command, 124, decoded(error.stdout), decoded(error.stderr) + "\ncommand timed out")
        except OSError as error:
            result = subprocess.CompletedProcess(command, 125, "", str(error))
        (out / f"command-{command_count:03d}.json").write_text(json.dumps({
            "command": command, "returncode": result.returncode, "stdout": result.stdout,
            "stderr": result.stderr, "elapsedSeconds": time.monotonic() - started,
        }, indent=2))
        if must and result.returncode:
            raise RuntimeError(f"command failed {command}: {result.stderr[-4000:]} {result.stdout[-4000:]}")
        return result

    def tool(*arguments, timeout=180):
        return run(compose + ["run", "--rm", "-T", "--no-deps", "client", MAIN] + list(arguments), timeout)

    def assert_running():
        status = run(compose + ["ps", "-a", "--format", "json"])
        for line in status.stdout.splitlines():
            if line.strip():
                row = json.loads(line)
                if row.get("Service") in managed and row.get("State") in ("exited", "dead"):
                    raise RuntimeError("owned service exited before readiness: " + row.get("Service", "?"))

    def wait_nodes(selected):
        deadline = time.monotonic() + 100
        while time.monotonic() < deadline:
            assert_running()
            try:
                runtimes = {service: json.loads((control / f"runtime-{service}.json").read_text()) for service in selected}
                if all(row["storageLevels"] == [2, 2, 2] for row in runtimes.values()):
                    return
            except (FileNotFoundError, json.JSONDecodeError):
                pass
            time.sleep(0.25)
        raise RuntimeError("engines did not reach all-member sync level 2")

    def wait_postgres():
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            assert_running()
            if run(compose + ["exec", "-T", "postgres", "pg_isready", "-U", "exchange", "-d", "exchange"], must=False).returncode == 0:
                return
            time.sleep(0.5)
        raise RuntimeError("PostgreSQL did not become ready")

    def wait_http(service):
        address = run(compose + ["port", service, "8080"]).stdout.strip()
        url = "http://" + address + "/actuator/health"
        deadline = time.monotonic() + 100
        while time.monotonic() < deadline:
            assert_running()
            try:
                with urllib.request.urlopen(url, timeout=2) as response:
                    if response.status == 200:
                        return {"service": service, "url": url, "body": response.read().decode()}
            except (OSError, urllib.error.URLError):
                pass
            time.sleep(0.5)
        raise RuntimeError(f"HTTP health did not become ready: {service}")

    def inspect_services():
        ids = [run(compose + ["ps", "-q", service]).stdout.strip() for service in managed]
        assert all(ids), ids
        return json.loads(run(["docker", "inspect"] + ids).stdout)

    def cgroup_snapshot(command):
        script = "for f in cpu.stat cpu.max memory.current memory.peak memory.max; do echo FILE:$f; cat /sys/fs/cgroup/$f 2>/dev/null || true; done"
        output = run(command + ["sh", "-c", script]).stdout
        sections, current = {}, None
        for line in output.splitlines():
            if line.startswith("FILE:"):
                current = line[5:]
                sections[current] = []
            elif current:
                sections[current].append(line)
        cpu = {line.split()[0]: int(line.split()[1]) for line in sections.get("cpu.stat", [])}
        assert "usage_usec" in cpu, output
        return {"capturedMonotonic": time.monotonic(), "cpu": cpu, "raw": sections}

    def cgroups():
        return {service: cgroup_snapshot(compose + ["exec", "-T", service]) for service in managed}

    def resource_deltas(before, after):
        deltas = {}
        for service in before:
            seconds = after[service]["capturedMonotonic"] - before[service]["capturedMonotonic"]
            cpu = {key: value - before[service]["cpu"].get(key, 0) for key, value in after[service]["cpu"].items()}
            assert seconds > 0 and all(value >= 0 for value in cpu.values()), (service, cpu)
            cpu["intervalSeconds"] = seconds
            cpu["averageCoresUsed"] = cpu["usage_usec"] / 1_000_000 / seconds
            deltas[service] = cpu
        return deltas

    def load_tool(*arguments, timeout=360):
        # Hold the container around the Java process so neither endpoint counter is lost to --rm.
        # The gates and accounting are outside both timed cohorts.
        name = project + "-producer"
        shell = (
            "while [ ! -e /control/producer-go ]; do sleep 0.05; done; "
            "java --add-opens=java.base/jdk.internal.misc=ALL-UNNAMED "
            "--add-opens=java.base/java.util.zip=ALL-UNNAMED "
            "-cp '/app/test-classes:/app/classes:/app/lib/*' \"$@\"; "
            "code=$?; printf '%s' \"$code\" > /control/producer-exit-code; "
            "while [ ! -e /control/producer-release ]; do sleep 0.05; done; exit \"$code\""
        )
        command = compose + ["run", "--rm", "-T", "--no-deps", "--name", name, "--entrypoint", "sh", "client",
                             "-c", shell, "benchmark-producer", MAIN] + list(arguments)
        (out / "producer-command.json").write_text(json.dumps(command, indent=2))
        with (out / "producer-stdout.log").open("w") as stdout, (out / "producer-stderr.log").open("w") as stderr:
            process = subprocess.Popen(command, env=env, cwd=root, text=True, stdout=stdout, stderr=stderr)
            try:
                startup_deadline = time.monotonic() + 40
                while True:
                    if process.poll() is not None:
                        raise RuntimeError("producer exited before its startup gate; see producer-stderr.log")
                    inspected = run(["docker", "inspect", name], must=False)
                    if inspected.returncode == 0:
                        container = json.loads(inspected.stdout)[0]
                        if container["State"]["Running"]:
                            break
                    if time.monotonic() > startup_deadline:
                        raise RuntimeError("producer startup gate timed out")
                    time.sleep(0.1)
                assert container["HostConfig"]["NanoCpus"] == 2_000_000_000, container["HostConfig"]
                assert container["HostConfig"]["PidsLimit"] == 512, container["HostConfig"]
                evidence["producerContainer"] = container
                before = cgroup_snapshot(["docker", "exec", name])
                (control / "producer-go").write_text("go")
                deadline = time.monotonic() + timeout
                while not (control / "producer-exit-code").exists() or not (control / "producer-exit-code").read_text().strip():
                    if process.poll() is not None:
                        raise RuntimeError("producer exited without a completion marker; see producer-stderr.log")
                    if time.monotonic() > deadline:
                        raise RuntimeError("producer load timed out")
                    time.sleep(0.1)
                # The exit file exists only after Java has terminated; the shell holds its cgroup alive.
                after = cgroup_snapshot(["docker", "exec", name])
                evidence["producerCgroups"] = {
                    "before": before, "after": after,
                    "delta": resource_deltas({"producer": before}, {"producer": after})["producer"],
                    "scope": "full Java load process including seed/readiness/warmup/measurement/replay/checkpoint; shell-held cgroup endpoints outside timed cohorts",
                    "cpuQuota": "2 cores", "endpointCountersComplete": True,
                }
                code = int((control / "producer-exit-code").read_text())
                (control / "producer-release").write_text("release")
                process.wait(timeout=30)
                if code or process.returncode:
                    raise RuntimeError(f"producer load failed: java={code}, compose={process.returncode}; see producer logs")
            finally:
                (control / "producer-release").write_text("release")
                if process.poll() is None:
                    run(["docker", "rm", "-f", name], timeout=25, must=False)
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=10)

    harness = root / "app-api/src/test/kotlin/com/exchange/core/api/trading/infrastructure/aeron/MarketOrderComparisonTool.kt"
    evidence = {
        "case": args.case, "label": args.label, "project": project,
        "startedUtc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "reportDirectory": str(out), "summaryPath": str(summary_path),
        "harnessSourceSha256": sha256(harness), "runnerSha256": sha256(__file__),
        "warmupOrders": args.warmup_orders, "measurementOrders": args.measure_orders, "outstandingLimit": OUTSTANDING,
        "entryPath": "direct Aeron" if not active_was else "HAProxy -> " + "+".join(active_was),
        "wasScope": "unchanged production main class and production classpath; local quorum protection; no query projection consumer",
        "postgresScope": "required startup datasource/Flyway; no order/query projection writes during load",
        "cgroupScope": "before/after the whole load process, including untimed seed, readiness, warmup, measurement, replay and final checkpoints",
        "receiptAcknowledgements": "none; fixed cohort fits per-user 4096 window",
        "overrideSha256": sha256(override),
    }
    if proxy_config:
        evidence["haproxyConfigSha256"] = sha256(proxy_config)
    try:
        manifest_path = root / "engineering/results/was-scaleout-226/artifact-manifest.json"
        evidence["artifactManifest"] = json.loads(manifest_path.read_text())
        image = json.loads(run(["docker", "image", "inspect", args.image]).stdout)[0]
        evidence["image"] = image
        assert image["Id"] == evidence["artifactManifest"]["imageId"], "image differs from frozen artifact manifest"
        assert evidence["harnessSourceSha256"] == evidence["artifactManifest"]["harnessSourceSha256"], "harness source differs from frozen image"
        evidence["host"] = run(["sysctl", "-n", "hw.model", "hw.ncpu", "hw.memsize"]).stdout.strip().splitlines()
        evidence["dockerInfo"] = json.loads(run(["docker", "info", "--format", "{{json .}}"]).stdout)
        evidence["composeConfig"] = json.loads(run(compose + ["config", "--format", "json"]).stdout)
        if active_was:
            for image_name in (POSTGRES_IMAGE, HAPROXY_IMAGE):
                inspected = run(["docker", "image", "inspect", image_name], must=False)
                if inspected.returncode:
                    run(["docker", "pull", image_name], timeout=180)
                    inspected = run(["docker", "image", "inspect", image_name])
                evidence.setdefault("infrastructureImages", {})[image_name] = json.loads(inspected.stdout)[0]
            run(["docker", "run", "--rm", "--network", "none", "--add-host", "was1:127.0.0.1", "--add-host", "was2:127.0.0.1", "--mount", f"type=bind,source={proxy_config},target=/usr/local/etc/haproxy/haproxy.cfg,readonly", HAPROXY_IMAGE,
                 "haproxy", "-c", "-f", "/usr/local/etc/haproxy/haproxy.cfg"])
        tool("setup")
        first, second = ["funds1", "matching2"], ["funds0", "matching0"]
        run(compose + ["up", "-d", "--no-deps"] + first)
        time.sleep(4)
        run(compose + ["up", "-d", "--no-deps"] + second)
        time.sleep(1)
        run(compose + ["up", "-d", "--no-deps"] + [service for service in ENGINE_SERVICES if service not in first + second])
        wait_nodes(ENGINE_SERVICES)
        time.sleep(0.5)
        runtime = {service: json.loads((control / f"runtime-{service}.json").read_text()) for service in ENGINE_SERVICES}
        leaders = {role: [service for service in ENGINE_SERVICES if service.startswith(role) and runtime[service]["clusterRole"] == "LEADER"] for role in ("funds", "matching")}
        assert leaders == {"funds": ["funds1"], "matching": ["matching2"]}, leaders
        evidence.update(leadersBefore=leaders, runtimeBefore=runtime)
        if active_was:
            run(compose + ["up", "-d", "--no-deps", "postgres"])
            wait_postgres()
            run(compose + ["up", "-d", "--no-deps"] + active_was)
            evidence["httpHealthBeforeSeed"] = [wait_http(service) for service in active_was]
            run(compose + ["up", "-d", "--no-deps", "lb"])
            evidence["httpHealthBeforeSeed"].append(wait_http("lb"))
        evidence["containersBefore"] = inspect_services()
        for container in evidence["containersBefore"]:
            service = container["Config"]["Labels"]["com.docker.compose.service"]
            expected_cpu = 0.5 if service in ("lb", "postgres") else 1.0
            expected_memory = 128 if service == "lb" else 256 if service == "postgres" else 768
            assert container["HostConfig"]["NanoCpus"] == int(expected_cpu * 1_000_000_000), (service, container["HostConfig"])
            assert container["HostConfig"]["Memory"] == expected_memory * 1024 * 1024, (service, container["HostConfig"])
            if service in active_was + ENGINE_SERVICES:
                assert container["Image"] == image["Id"], (service, container["Image"], image["Id"])
        evidence["cgroupsBefore"] = cgroups()
        if active_was:
            load_tool("http-load", "http://lb:8080", str(args.warmup_orders), str(args.measure_orders), str(OUTSTANDING),
                      ",".join(f"http://{service}:8080" for service in active_was))
        else:
            load_tool("load", "GTC", str(args.warmup_orders), str(args.measure_orders), str(OUTSTANDING), "0")
        evidence["cgroupsAfter"] = cgroups()
        evidence["cgroupDeltas"] = resource_deltas(evidence["cgroupsBefore"], evidence["cgroupsAfter"])
        result = json.loads((control / "result.json").read_text())
        load_check(result, args.case, args.warmup_orders, args.measure_orders, active_was)
        states = {service: json.loads((control / f"checkpoint-{service}.json").read_text()) for service in ENGINE_SERVICES}
        financial_check(result, states, args.warmup_orders, args.measure_orders)
        after = {service: json.loads((control / f"runtime-{service}.json").read_text()) for service in ENGINE_SERVICES}
        assert all(after[service]["bootId"] == runtime[service]["bootId"] and after[service]["clusterRole"] == runtime[service]["clusterRole"] for service in ENGINE_SERVICES)
        assert all(row["storageLevels"] == [2, 2, 2] for row in after.values()), after
        evidence.update(result=result, states=states, runtimeAfter=after, containersAfter=inspect_services(), financialInvariantPassed=True, stableEngineProcesses=True, success=True)
    except BaseException as error:
        evidence.update(success=False, error=repr(error))
        raise
    finally:
        cleanup_errors = []
        try:
            try:
                run(compose + ["logs", "--no-color", "--tail", "150"], timeout=30, must=False)
            except BaseException as error:
                cleanup_errors.append("logs: " + repr(error))
        finally:
            try:
                stopped = run(compose + ["down", "--volumes", "--remove-orphans", "--timeout", "15"], timeout=100, must=False)
                evidence["cleanupExitCode"] = stopped.returncode
                if stopped.returncode:
                    cleanup_errors.append("compose down returned " + str(stopped.returncode))
            except BaseException as error:
                cleanup_errors.append("compose down: " + repr(error))
            finally:
                for key, command in (
                    ("containersRemaining", ["docker", "ps", "-aq", "--filter", f"label=com.docker.compose.project={project}"]),
                    ("volumesRemaining", ["docker", "volume", "ls", "-q", "--filter", f"label=com.docker.compose.project={project}"]),
                    ("networksRemaining", ["docker", "network", "ls", "-q", "--filter", f"label=com.docker.compose.project={project}"]),
                ):
                    try:
                        remaining = run(command, timeout=20, must=False)
                        evidence[key] = remaining.stdout.strip()
                        if remaining.returncode or evidence[key]:
                            cleanup_errors.append(key + ": " + str(remaining.returncode) + " " + evidence[key])
                    except BaseException as error:
                        cleanup_errors.append(key + ": " + repr(error))
                evidence["cleanupErrors"] = cleanup_errors
                evidence["cleanupVerified"] = not cleanup_errors
                if cleanup_errors:
                    evidence["success"] = False
                (out / "evidence.json").write_text(json.dumps(evidence, indent=2))
                summary = {key: evidence[key] for key in (
                    "case", "label", "project", "startedUtc", "reportDirectory", "summaryPath", "harnessSourceSha256", "runnerSha256",
                    "warmupOrders", "measurementOrders", "outstandingLimit", "entryPath", "wasScope", "postgresScope", "cgroupScope",
                    "receiptAcknowledgements", "artifactManifest", "result", "cgroupDeltas", "producerCgroups", "financialInvariantPassed", "stableEngineProcesses",
                    "success", "error", "cleanupVerified", "cleanupErrors",
                ) if key in evidence}
                summary["imageId"] = evidence.get("image", {}).get("Id")
                summary["infrastructureImageIds"] = {name: value["Id"] for name, value in evidence.get("infrastructureImages", {}).items()}
                summary["limits"] = [{"service": row["Config"]["Labels"]["com.docker.compose.service"], "imageId": row["Image"],
                                      "nanoCpus": row["HostConfig"]["NanoCpus"], "memoryBytes": row["HostConfig"]["Memory"],
                                      "pidsLimit": row["HostConfig"]["PidsLimit"]} for row in evidence.get("containersBefore", [])]
                if "producerContainer" in evidence:
                    row = evidence["producerContainer"]
                    summary["limits"].append({"service": "producer", "imageId": row["Image"],
                                              "nanoCpus": row["HostConfig"]["NanoCpus"], "memoryBytes": row["HostConfig"]["Memory"],
                                              "pidsLimit": row["HostConfig"]["PidsLimit"]})
                summary_path.write_text(json.dumps(summary, indent=2))
                print("Raw report: " + str(out), flush=True)
                print("Result: " + str(summary_path), flush=True)
    if not evidence.get("success") or not evidence.get("cleanupVerified"):
        raise RuntimeError("comparison or cleanup failed; see " + str(out / "evidence.json"))
    print(json.dumps({"case": args.case, "measurement": evidence["result"]["phases"][1], "financialInvariantPassed": True, "cleanupVerified": True}, indent=2), flush=True)


if __name__ == "__main__":
    main()
