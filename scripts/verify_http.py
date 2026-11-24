"""Exercise session, authorization and the ledger workflows against a disposable app."""
import datetime
import http.cookiejar
import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request
import uuid

BASE = "http://127.0.0.1:8303"


def session(user):
    client = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
    html = client.open(BASE + "/login").read().decode()
    token = re.search(r'name="_csrf"[^>]+value="([^"]+)"', html).group(1)
    response = client.open(BASE + "/login", urllib.parse.urlencode({
        "_csrf": token, "username": user, "password": os.environ["LEDGER_" + user.upper() + "_PASSWORD"]
    }).encode())
    assert response.url == BASE + "/" and b"Accounts and ledger" in response.read()
    details = json.load(client.open(BASE + "/api/session"))
    assert details["username"] == user
    return client, {details["csrfHeader"]: details["csrf"]}


def request(client, path, expected, body=None, headers=None):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(BASE + path, data, headers={"Content-Type": "application/json", **(headers or {})})
    try:
        response = client.open(req)
    except urllib.error.HTTPError as error:
        response = error
    assert response.status == expected, (path, response.status, expected, response.read().decode())
    payload = response.read()
    return json.loads(payload) if payload else None


operator, csrf = session("operator")
auditor, auditor_csrf = session("auditor")
request(auditor, "/api/accounts", 200)
request(auditor, "/api/accounts", 403, {"name": "Forbidden", "openingMinor": 0}, auditor_csrf)
request(operator, "/api/accounts", 403, {"name": "Missing CSRF", "openingMinor": 0})
run = uuid.uuid4().hex[:8]
first = request(operator, "/api/accounts", 201, {"name": f"Demo operating account {run}", "openingMinor": 100000}, csrf)
second = request(operator, "/api/accounts", 201, {"name": f"Demo settlement account {run}", "openingMinor": 0}, csrf)
command = {"from": first["id"], "to": second["id"], "amountMinor": 25000, "memo": "Settlement demo"}
headers = {**csrf, "Idempotency-Key": str(uuid.uuid4())}
posted = request(operator, "/api/transfers", 201, command, headers)
assert request(operator, "/api/transfers", 200, command, headers)["id"] == posted["id"]
assert request(operator, "/api/transfers", 409, {**command, "amountMinor": 1}, headers)["error"]
balances = {account["id"]: account["balanceMinor"] for account in request(auditor, "/api/accounts", 200)}
assert (balances[first["id"]], balances[second["id"]]) == (75000, 25000)
account_path = "/api/accounts/" + first["id"]
assert len(request(auditor, account_path + "/history", 200)) == 2
records = [{"externalId": "demo-import", "bookedOn": datetime.datetime.now(datetime.timezone.utc).date().isoformat(),
            "amountMinor": -25000, "reference": posted["id"]}]
assert request(operator, account_path + "/statements", 201, records, csrf)["inserted"] == 1
assert request(operator, account_path + "/statements", 200, records, csrf)["replay"]
line = request(auditor, account_path + "/statements", 200)[0]
assert line["status"] == "CANDIDATE"
request(operator, account_path + "/statements/" + str(line["id"]) + "/match", 204,
        {"journalId": posted["id"], "reason": "Synthetic statement reference confirmed"}, csrf)
assert request(auditor, account_path + "/statements", 200)[0]["status"] == "MATCHED"
request(operator, "/api/transfers/" + posted["id"] + "/reverse", 201, {}, {**csrf, "Idempotency-Key": str(uuid.uuid4())})
print("HTTP verification passed: dashboard, role enforcement, CSRF, transfer, replay/conflict, balances, history, import/replay, matching, reversal.")
