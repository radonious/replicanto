"""Двухузловая демонстрация обмена через модуль replicanto-sync."""

import json
import os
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


def main():
    a = int(os.getenv("REPLICANTO_HTTP_A_PORT", "58081"))
    b = int(os.getenv("REPLICANTO_HTTP_B_PORT", "58082"))
    assert [call(port, "GET", "/health") for port in (a, b)] == [
        {"replicaId": "A", "syncProtocol": "peer"},
        {"replicaId": "B", "syncProtocol": "peer"},
    ], "Запустите A и B с протоколом peer."
    team = str(uuid4())
    path = f"/teams/{team}"
    call(a, "POST", "/teams", {
        "id": team, "operationId": str(uuid4()), "name": "Список покупок", "incidentId": "milk",
    })
    for port in (a, b):
        call(port, "POST", "/sync/run")
    assert [call(port, "GET", path)["activeIncidents"] for port in (a, b)] == [["milk"], ["milk"]]

    try:
        for port in (a, b):
            call(port, "POST", "/sync/link", {"enabled": False})
        call(a, "POST", f"{path}/close", {"operationId": str(uuid4()), "incidentId": "milk"})
        call(b, "POST", f"{path}/activate", {"operationId": str(uuid4()), "incidentId": "apples"})
        assert call(a, "GET", path)["activeIncidents"] == []
        assert set(call(b, "GET", path)["activeIncidents"]) == {"milk", "apples"}
        print("Без связи: A вычеркнул молоко, B добавил яблоки.")
    finally:
        for port in (a, b):
            call(port, "POST", "/sync/link", {"enabled": True})

    before = [call(port, "GET", "/sync/metrics")["deltaRequests"] for port in (a, b)]
    for port in (a, b):
        call(port, "POST", "/sync/run")
    for port, count in zip((a, b), before):
        assert call(port, "GET", path)["activeIncidents"] == ["apples"]
        assert call(port, "GET", "/sync/metrics")["deltaRequests"] > count, "Запустите узлы с REPLICANTO_SYNC_MODE=delta."
    print("После обмена дельтами на обеих репликах остались яблоки.")


if __name__ == "__main__":
    main()
