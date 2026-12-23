"""Двухузловая демонстрация обмена через модуль replicanto-sync."""

import json
import os
from time import monotonic, sleep
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4


def call(port, method, path, payload=None):
    data = None if payload is None else json.dumps(payload).encode()
    request = Request(
        f"http://127.0.0.1:{port}{path}",
        data=data,
        headers={"Content-Type": "application/json"},
        method=method,
    )
    with urlopen(request, timeout=15) as response:
        return json.load(response)


def wait_until(predicate, description, timeout=30):
    deadline = monotonic() + timeout
    while monotonic() < deadline:
        try:
            if predicate():
                return
        except HTTPError as error:
            if error.code != 404:
                raise
        sleep(0.1)
    raise AssertionError(f"Не выполнено условие: {description}")


def metrics(port):
    return call(port, "GET", "/sync/metrics")


def main():
    a = int(os.getenv("REPLICANTO_HTTP_A_PORT", "58081"))
    b = int(os.getenv("REPLICANTO_HTTP_B_PORT", "58082"))
    ports = (a, b)
    assert [call(port, "GET", "/health") for port in ports] == [
        {"replicaId": "A", "syncProtocol": "peer"},
        {"replicaId": "B", "syncProtocol": "peer"},
    ], "Запустите A и B с протоколом peer."
    assert all(call(port, "GET", "/sync")["automatic"] for port in ports), (
        "Запустите узлы с REPLICANTO_SYNC_AUTO=true."
    )
    team = str(uuid4())
    path = f"/teams/{team}"
    starting = [metrics(port)["fullRequests"] for port in ports]
    call(a, "POST", "/teams", {
        "id": team, "operationId": str(uuid4()), "name": "Команда",
        "incidentId": "incident-1",
    })

    def equal_state(expected):
        return all(
            set(call(port, "GET", path)["activeIncidents"]) == expected
            for port in ports
        ) and call(a, "GET", f"{path}/snapshot") == call(b, "GET", f"{path}/snapshot")

    wait_until(
        lambda: equal_state({"incident-1"}) and all(
            metrics(port)["fullRequests"] > count
            for port, count in zip(ports, starting)
        ),
        "начальная сходимость и подтверждение снимков обоих узлов",
    )
    print("Обе реплики автоматически получили исходное состояние.")

    try:
        for port in ports:
            call(port, "POST", "/sync/link", {"enabled": False})
        call(a, "POST", f"{path}/close", {
            "operationId": str(uuid4()), "incidentId": "incident-1",
        })
        call(b, "POST", f"{path}/activate", {
            "operationId": str(uuid4()), "incidentId": "incident-2",
        })
        assert call(a, "GET", path)["activeIncidents"] == []
        assert set(call(b, "GET", path)["activeIncidents"]) == {"incident-1", "incident-2"}
        before = [metrics(port)["deltaRequests"] for port in ports]
        print("При разрыве связи: A удалил incident-1, B добавил incident-2.")
    finally:
        for port in ports:
            call(port, "POST", "/sync/link", {"enabled": True})

    wait_until(
        lambda: equal_state({"incident-2"}) and all(
            metrics(port)["deltaRequests"] > count
            for port, count in zip(ports, before)
        ),
        "сходимость и автоматическая отправка дельт",
    )
    print("После восстановления связи обе реплики автоматически сошлись: [incident-2].")
    print("Число отправленных дельт:", [metrics(port)["deltaRequests"] for port in ports])


if __name__ == "__main__":
    main()
