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


def verify_annotated_fields(ports):
    a, b = ports
    project_id = str(uuid4())
    path = f"/projects/{project_id}"
    url = f"{path}/full-snapshot"
    api(a, "POST", "/projects", {"id": project_id, "operationId": str(uuid4()), "name": "Multi", "label": "base"})

    def apply(port, field, operation, parameters, operation_id=None, expected=200):
        return api(port, "POST", f"{path}/fields/{field}/{operation}",
                   {"operationId": operation_id or str(uuid4()), "parameters": parameters}, expected=expected)

    def sync():
        api(b, "PUT", url, api(a, "GET", url), expected=204)
        api(a, "PUT", url, api(b, "GET", url), expected=204)
        return [api(port, "GET", path) for port in ports]

    apply(a, "status", "write", {"value": "ACTIVE"})
    initial = api(a, "GET", url)
    assert set(initial["fields"]) == {"status", "labels", "balance", "visits", "contributors", "description"}
    api(b, "PUT", url, initial, expected=204)
    assert api(b, "GET", path)["status"] == "ACTIVE"
    apply(a, "status", "write", {"value": "DRAFT"})
    apply(b, "status", "write", {"value": "REVIEW"})
    assert all(view["status"] == "REVIEW" for view in sync())

    apply(a, "status", "write", {"value": "ARCHIVED"})
    apply(b, "labels", "add", {"element": "remote"})
    for port, view in zip(ports, sync()):
        assert view["status"] == "ARCHIVED" and set(view["labels"]) == {"base", "remote"}
        assert project_id not in {item["id"] for item in api(port, "GET", "/projects")}
    print("LWW-Register и OR-Set сошлись независимо. Архив скрыт в списке.")

    operation = str(uuid4())
    assert apply(a, "balance", "increment", {"amount": 5}, operation)["result"] == "APPLIED"
    assert apply(a, "balance", "increment", {"amount": 5}, operation)["result"] == "ALREADY_APPLIED"
    apply(a, "balance", "increment", {"amount": 5})
    apply(a, "balance", "decrement", {"amount": 5}, operation, expected=409)
    apply(b, "balance", "decrement", {"amount": 3})
    assert all(view["balance"] == 7 for view in sync())
    print("PN-Counter подтвердил дедупликацию по ID и независимость команд с разными ID.")

    apply(a, "visits", "increment", {"amount": 2})
    apply(b, "visits", "increment", {"amount": 3})
    apply(a, "contributors", "add", {"element": "Ada"})
    apply(b, "contributors", "add", {"element": "Grace"})
    assert all(view["visits"] == 5 and set(view["contributors"]) == {"Ada", "Grace"} for view in sync())
    print("G-Counter и G-Set объединили независимые изменения.")

    apply(a, "description", "insert", {"index": 0, "text": "A"})
    apply(b, "description", "insert", {"index": 0, "text": "B"})
    assert all(view["description"] == "BA" for view in sync())
    old = api(a, "GET", url)
    apply(a, "description", "remove", {"from": 0, "until": 1})
    sync()
    api(a, "PUT", url, old, expected=204)
    assert api(a, "GET", path)["description"] == "A"

    # Формат корректен, но ссылка на предшественника отсутствует. Импорт должен откатить
    # создание строки и запись OR-Set, которые выполняются раньше слияния текста.
    bad_id = str(uuid4())
    bad = api(a, "GET", url) | {"id": bad_id}
    live = next(entry for entry in bad["fields"]["description"]["state"]["entries"] if entry["symbol"] == "A")
    live["previous"] = {"replicaId": "absent", "clock": 1}
    live["id"]["clock"] = 20
    api(b, "PUT", f"/projects/{bad_id}/full-snapshot", bad, expected=400)
    api(b, "GET", f"/projects/{bad_id}", expected=404)
    assert sql(1, f"select count(*) from {SCHEMA}.replicanto_crdt_state where entity_id='{bad_id}'") == "0"
    assert sql(1, f"select count(*) from {SCHEMA}.replicanto_crdt_state where entity_id='{project_id}'") == "6"
    print("Полный снимок сохранил шесть полей. Ошибка слияния откатила создание сущности.")

    race_id = str(uuid4())
    race_url = f"/projects/{race_id}/full-snapshot"
    new = api(a, "GET", url) | {"id": race_id}
    concurrent = initial | {"id": race_id}
    with ThreadPoolExecutor(max_workers=2) as workers:
        calls = [workers.submit(request, b, "PUT", race_url, value) for value in (new, concurrent)]
        for future, value in zip(calls, (new, concurrent)):
            status, details = future.result()
            if status == 503:
                api(b, "PUT", race_url, value, expected=204)
            else:
                assert status == 204, details
    actual = api(b, "GET", f"/projects/{race_id}")
    expected = api(a, "GET", path) | {"id": race_id}
    for key in ("labels", "contributors"):
        actual[key] = sorted(actual[key])
        expected[key] = sorted(expected[key])
    assert actual == expected, (actual, expected)
    assert sql(1, f"select count(*) from {SCHEMA}.project where id='{race_id}'") == "1"
    assert sql(1, f"select count(*) from {SCHEMA}.replicanto_crdt_state where entity_id='{race_id}'") == "6"
    print("Конкурентные первые полные снимки сошлись в одной строке с шестью полями.")
    return path


def verify_managed_labels(ports):
    a, b = ports
    project_id = str(uuid4())
    path = f"/projects/{project_id}"
    api(a, "POST", "/projects/managed", {"id": project_id, "name": "Managed", "labels": ["urgent"]}, expected=204)
    deliver(b, path, snapshot(a, path))
    api(a, "POST", f"{path}/managed-labels", {"add": [], "remove": ["urgent"]}, expected=204)
    api(b, "POST", f"{path}/managed-labels", {"add": ["backend"], "remove": []}, expected=204)
    deliver(a, path, snapshot(b, path))
    deliver(b, path, snapshot(a, path))
    for port in ports:
        assert api(port, "GET", path)["labels"] == ["backend"]
    assert snapshot(a, path) == snapshot(b, path)
    print("Обычные методы Set на двух узлах сохранили независимую правку и удаление.")


def main():
    assert DB_PORTS[0] != DB_PORTS[1], "Нужны разные порты PostgreSQL."
    servers = [sql(node, "select system_identifier from pg_control_system()") for node in (0, 1)]
    assert servers[0] != servers[1], "Нужны два отдельных кластера PostgreSQL."
    java = Path(os.environ["JAVA_HOME"]) / "bin" / "java"
    jar = EXAMPLE / "build/libs/replicanto-spring-boot.jar"
    assert jar.is_file(), "Сначала соберите bootJar."
    logs = Path(tempfile.mkdtemp(prefix="replicanto-spring-"))
    ports = http_ports()
    def launch(index, replica, log):
        env = os.environ | {
            "REPLICANTO_REPLICA_ID": replica, "REPLICANTO_HTTP_PORT": str(ports[index]),
            "REPLICANTO_JDBC_URL": f"jdbc:postgresql://127.0.0.1:{DB_PORTS[index]}/replicanto?ApplicationName={SCHEMA}_{replica}",
            "REPLICANTO_JDBC_USER": DB_USER, "REPLICANTO_JDBC_PASSWORD": DB_PASSWORD,
            "REPLICANTO_DB_SCHEMA": SCHEMA,
        }
        with log.open("w") as output:
            return subprocess.Popen([java, "-jar", jar], env=env, stdout=output, stderr=output)

    processes = []
    try:
        for index, replica in enumerate(("A", "B")):
            processes.append(launch(index, replica, logs / f"{replica}.log"))
        for index, replica in enumerate(("A", "B")):
            wait_ready(processes[index], ports[index], logs / f"{replica}.log")
        verify(ports)
        verify_rollback(ports[0])
        verify_first_delivery(ports[1])
        verify_local_write_and_import(ports[0])
        path = verify_annotated_fields(ports)
        verify_managed_labels(ports)
        processes[0].terminate()
        processes[0].wait(timeout=10)
        restart_log = logs / "A-restarted.log"
        processes[0] = launch(0, "A", restart_log)
        wait_ready(processes[0], ports[0], restart_log)
        assert api(ports[0], "GET", path)["description"] == "A"
        assert api(ports[0], "POST", f"{path}/fields/description/insert",
                   {"operationId": str(uuid4()), "parameters": {"index": 1, "text": "!"}})["result"] == "APPLIED"
        api(ports[1], "PUT", f"{path}/full-snapshot", api(ports[0], "GET", f"{path}/full-snapshot"), expected=204)
        assert api(ports[1], "GET", path)["description"] == "A!"
        print("ReplicatedText сохранил правку и продолжил обмен после перезапуска.")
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
