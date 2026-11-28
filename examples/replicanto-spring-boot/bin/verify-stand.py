"""Проверка двух Spring Boot-процессов на отдельных PostgreSQL через HTTP и psql."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen
from uuid import uuid4

EXAMPLE = Path(__file__).resolve().parents[1]
DB_PORTS = (int(os.getenv("REPLICANTO_DB_A_PORT", "55433")), int(os.getenv("REPLICANTO_DB_B_PORT", "55434")))
DB_USER = os.getenv("REPLICANTO_JDBC_USER", "replicanto")
DB_PASSWORD = os.getenv("REPLICANTO_JDBC_PASSWORD", "replicanto_local")
SCHEMA = f"replicanto_spring_test_{uuid4().hex}"


def sql(node, statement):
    return subprocess.check_output([
        os.getenv("REPLICANTO_PSQL", "psql"), "-XAtq", "-h", "127.0.0.1",
        "-p", str(DB_PORTS[node]), "-U", DB_USER, "-d", "replicanto", "-v", "ON_ERROR_STOP=1",
        "-c", statement,
    ], env=os.environ | {"PGPASSWORD": DB_PASSWORD, "PGCONNECT_TIMEOUT": "5"}, text=True).strip()


def http_ports():
    with socket.socket() as a, socket.socket() as b:
        for port in (a, b):
            port.bind(("127.0.0.1", 0))
        return a.getsockname()[1], b.getsockname()[1]


def request(port, method, path, payload=None):
    body = json.dumps(payload).encode() if payload is not None else None
    req = Request(f"http://127.0.0.1:{port}{path}", body, {"Content-Type": "application/json"}, method=method)
    try:
        with urlopen(req, timeout=12) as response:
            content = response.read()
            return response.status, json.loads(content) if content else None
    except HTTPError as failure:
        return failure.code, failure.read().decode()


def api(port, method, path, payload=None, expected=200):
    status, result = request(port, method, path, payload)
    assert status == expected, (port, method, path, status, expected, result)
    return result


def wait_ready(process, port, log):
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(log.read_text())
        try:
            status, _ = request(port, "GET", f"/projects/{uuid4()}")
            if status == 404:
                return
        except (URLError, TimeoutError):
            pass
        time.sleep(0.25)
    raise RuntimeError(f"Spring Boot не запустился. См. {log}")


def snapshot(port, base):
    return api(port, "GET", f"{base}/snapshot")


def deliver(port, base, state):
    api(port, "PUT", f"{base}/snapshot", state, expected=204)


def command(port, base, action, operation):
    return api(port, "POST", f"{base}/{action}", {"operationId": operation, "label": "urgent"})


def verify(ports):
    a, b = ports
    fixture = EXAMPLE.parent / "replicanto-postgres/src/test/resources/fixtures/december-team-snapshot.json"
    team_snapshot = json.loads(fixture.read_text())
    identifier = team_snapshot["id"]
    team = f"/teams/{identifier}"
    project = f"/projects/{identifier}"
    for port in ports:
        deliver(port, team, team_snapshot)
        assert snapshot(port, team) == team_snapshot
        assert api(port, "GET", team)["activeIncidents"] == []

    creation_id = str(uuid4())
    creation = {"id": identifier, "operationId": creation_id, "name": "Release", "label": "urgent"}
    assert api(a, "POST", "/projects", creation) == {"result": "APPLIED"}
    assert api(a, "POST", "/projects", creation) == {"result": "ALREADY_APPLIED"}
    api(a, "POST", f"{team}/activate", {"operationId": creation_id, "incidentId": "I42"}, expected=409)
    api(b, "GET", project, expected=404)

    first = snapshot(a, project)
    deliver(b, project, first)
    deliver(b, project, first)
    api(b, "PUT", f"{project}/snapshot", first | {"field": "unknown"}, expected=400)
    api(b, "PUT", f"{project}/snapshot", first | {"creation": {"name": "Other"}}, expected=409)
    command(a, project, "remove-label", str(uuid4()))
    command(b, project, "add-label", str(uuid4()))
    assert api(a, "GET", project)["labels"] == []
    assert api(b, "GET", project)["labels"] == ["urgent"]
    deliver(b, project, snapshot(a, project))
    old = snapshot(b, project)
    deliver(a, project, old)
    assert api(a, "GET", project)["labels"] == ["urgent"]
    command(a, project, "remove-label", str(uuid4()))
    deliver(b, project, snapshot(a, project))

    for index, port in enumerate(ports):
        deliver(port, project, old)
        assert api(port, "GET", project)["labels"] == []
        assert snapshot(port, team) == team_snapshot
        assert sql(index, f"select count(*) from {SCHEMA}.project") == "1"
        records = sql(index, f"select entity_type || '/' || field_id from {SCHEMA}.replicanto_crdt_state order by entity_type")
        assert records.splitlines() == ["project/labels", "team/active_incidents"]
        stored = json.loads(sql(index, f"select snapshot from {SCHEMA}.replicanto_crdt_state where entity_type = 'project'"))
        assert {(tag["replicaId"], tag["counter"]) for tag in stored["removedTags"]} == {("A", 1), ("B", 1)}
        assert sql(index, f"select count(*) from {SCHEMA}.replicanto_applied_operation where entity_type = 'team'") == "0"
        assert sql(index, f"select count(*) from {SCHEMA}.replicanto_applied_operation where field_id = 'labels'") == ("3" if index == 0 else "1")
    print("Team и Project с одинаковым UUID сохранили независимые снимки и журналы.")


def verify_rollback(port):
    project_id, operation_id = str(uuid4()), str(uuid4())
    path = f"/projects/{project_id}"
    api(port, "POST", "/projects", {
        "id": project_id, "operationId": str(uuid4()), "name": "Rollback", "label": "urgent",
    })
    before = snapshot(port, path)
    # Принудительная ошибка при записи журнала возникает после изменения поля и снимка.
    sql(0, f"""
        CREATE FUNCTION {SCHEMA}.reject_test_operation() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN RAISE EXCEPTION 'forced rollback'; END; $$;
        CREATE TRIGGER reject_test_operation BEFORE INSERT ON {SCHEMA}.replicanto_applied_operation
        FOR EACH ROW WHEN (NEW.operation_id = '{operation_id}'::uuid)
        EXECUTE FUNCTION {SCHEMA}.reject_test_operation();
    """)
    api(port, "POST", f"{path}/remove-label", {"operationId": operation_id, "label": "urgent"}, expected=500)
    assert api(port, "GET", path)["labels"] == ["urgent"]
    assert snapshot(port, path) == before
    assert sql(0, f"select count(*) from {SCHEMA}.replicanto_applied_operation where operation_id='{operation_id}'") == "0"
    sql(0, f"drop trigger reject_test_operation on {SCHEMA}.replicanto_applied_operation")
    assert command(port, path, "remove-label", operation_id) == {"result": "APPLIED"}
    assert api(port, "GET", path)["labels"] == []
    print("Сбой записи журнала откатил проекцию и снимок. Повтор команды прошёл.")


def verify_local_write_and_import(port):
    project_id, operation_id = str(uuid4()), str(uuid4())
    path = f"/projects/{project_id}"
    api(port, "POST", "/projects", {
        "id": project_id, "operationId": str(uuid4()), "name": "Overlap", "label": "urgent",
    })
    incoming = snapshot(port, path)
    incoming["state"]["additions"].append({
        "element": "from-B", "tag": {"replicaId": "B", "counter": 1},
    })
    # Задержка действует только на тестовую команду, пока она держит блокировку строки.
    sql(0, f"""
        CREATE FUNCTION {SCHEMA}.pause_test_operation() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN PERFORM pg_sleep(4); RETURN NEW; END; $$;
        CREATE TRIGGER pause_test_operation BEFORE INSERT ON {SCHEMA}.replicanto_applied_operation
        FOR EACH ROW WHEN (NEW.operation_id = '{operation_id}'::uuid)
        EXECUTE FUNCTION {SCHEMA}.pause_test_operation();
    """)
    with ThreadPoolExecutor(max_workers=1) as executor:
        local = executor.submit(command, port, path, "add-label", operation_id)
        deadline = time.monotonic() + 6
        while time.monotonic() < deadline:
            waiting = sql(0, f"""
                select exists (select 1 from pg_stat_activity
                 where application_name = '{SCHEMA}_A' and wait_event = 'PgSleep')
            """)
            if waiting == "t":
                break
            assert not local.done(), "Локальная команда завершилась до начала входящего слияния."
            time.sleep(0.05)
        else:
            raise AssertionError("Локальная команда не достигла контрольной точки.")
        deliver(port, path, incoming)
        assert local.result() == {"result": "APPLIED"}
    assert set(api(port, "GET", path)["labels"]) == {"urgent", "from-B"}
    record = json.loads(sql(0, f"select snapshot from {SCHEMA}.replicanto_crdt_state where entity_id='{project_id}'"))
    assert {(tag["replicaId"], tag["counter"]) for tag in (entry["tag"] for entry in record["additions"])} == {
        ("A", 1), ("A", 2), ("B", 1),
    }
    print("Пересекающиеся локальная команда и входящий снимок сохранили все метки.")


def verify_first_delivery(port):
    project_id = str(uuid4())
    path = f"/projects/{project_id}"
    snapshots = [
        {"type": "project", "id": project_id, "field": "labels", "creation": {"name": "Concurrent"},
         "state": {"version": 1, "additions": [{"element": value, "tag": {"replicaId": replica, "counter": 1}}],
                   "removedTags": []}}
        for value, replica in [("urgent", "A"), ("backend", "C")]
    ]
    with ThreadPoolExecutor(max_workers=2) as executor:
        statuses = list(executor.map(lambda state: request(port, "PUT", f"{path}/snapshot", state)[0], snapshots))
    assert 204 in statuses, statuses
    for status, state in zip(statuses, snapshots):
        assert status in (204, 503), statuses
        if status == 503:
            deliver(port, path, state)
    assert set(api(port, "GET", path)["labels"]) == {"urgent", "backend"}
    assert sql(1, f"select count(*) from {SCHEMA}.project where id='{project_id}'") == "1"
    assert sql(1, f"select count(*) from {SCHEMA}.replicanto_crdt_state where entity_id='{project_id}'") == "1"
    assert sql(1, f"select count(*) from {SCHEMA}.replicanto_applied_operation where entity_id='{project_id}'") == "0"
    assert len(snapshot(port, path)["state"]["additions"]) == 2
    print("Две первые доставки сохранили обе метки, одну строку проекта и пустой журнал.")


def main():
    assert DB_PORTS[0] != DB_PORTS[1], "Нужны разные порты PostgreSQL."
    servers = [sql(node, "select system_identifier from pg_control_system()") for node in (0, 1)]
    assert servers[0] != servers[1], "Нужны два отдельных кластера PostgreSQL."
    java = Path(os.environ["JAVA_HOME"]) / "bin" / "java"
    jar = EXAMPLE / "build/libs/replicanto-spring-boot.jar"
    assert jar.is_file(), "Сначала соберите bootJar."
    logs = Path(tempfile.mkdtemp(prefix="replicanto-spring-"))
    ports = http_ports()
    processes = []
    try:
        for index, replica in enumerate(("A", "B")):
            log = logs / f"{replica}.log"
            env = os.environ | {
                "REPLICANTO_REPLICA_ID": replica, "REPLICANTO_HTTP_PORT": str(ports[index]),
                "REPLICANTO_JDBC_URL": f"jdbc:postgresql://127.0.0.1:{DB_PORTS[index]}/replicanto?ApplicationName={SCHEMA}_{replica}",
                "REPLICANTO_JDBC_USER": DB_USER, "REPLICANTO_JDBC_PASSWORD": DB_PASSWORD,
                "REPLICANTO_DB_SCHEMA": SCHEMA,
            }
            with log.open("w") as output:
                processes.append(subprocess.Popen([java, "-jar", jar], env=env, stdout=output, stderr=output))
        for index, replica in enumerate(("A", "B")):
            wait_ready(processes[index], ports[index], logs / f"{replica}.log")
        verify(ports)
        verify_rollback(ports[0])
        verify_first_delivery(ports[1])
        verify_local_write_and_import(ports[0])
        print(f"Приёмка Spring Boot на двух PostgreSQL прошла. Логи в {logs}.")
    finally:
        for process in processes:
            if process.poll() is None:
                process.terminate()
        for process in processes:
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        for node in (0, 1):
            sql(node, f"drop schema if exists {SCHEMA} cascade")


if __name__ == "__main__":
    main()
