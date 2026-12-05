#!/usr/bin/env python3
"""End-to-end check of the running stack. Needs only Python 3 (no packages).

    python3 infra/scripts/smoke_test.py                   # stack on http://localhost
    LMS_URL=http://localhost:8088 python3 infra/scripts/smoke_test.py

Logs in through the real OAuth2 PKCE flow as the seeded demo users, then drives each
feature through the public API: roles, course authoring and approval, PDF upload, RAG
ingestion and answers, quizzes, certificates, leaderboards, notifications, live
sessions, plagiarism checks and tenant isolation. Exits non-zero if any check fails.

The RAG answer check needs GEMINI_API_KEY in infra/.env. Without a key it verifies that
the doubt fails with a clear reason instead, and reports the answer checks as skipped.
"""
import base64
import hashlib
import http.cookiejar
import json
import os
import secrets
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

BASE = os.environ.get("LMS_URL", "http://localhost").rstrip("/")
MAILHOG = os.environ.get("LMS_MAILHOG_URL", "http://localhost:8025").rstrip("/")
REDIRECT_URI = BASE + "/callback"
PASSWORD = "Demo1234!"
RUN_ID = str(int(time.time()))

# A fact no model could know without reading the uploaded PDF
SECRET_FACT = "The course mascot is a purple heron named Quillon"
QUESTION = "What animal is the course mascot and what is its name?"

failures = []
skipped = []


def check(name, condition, detail=""):
    print(f"  {'PASS' if condition else 'FAIL'}  {name}" + (f"  ({detail})" if detail and not condition else ""))
    if not condition:
        failures.append(name)
    return condition


def skip(name, reason):
    print(f"  SKIP  {name}  ({reason})")
    skipped.append(name)


def section(title):
    print(f"\n{title}")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def login(email, password=PASSWORD):
    """The authorization-code + PKCE flow the browser performs. Returns the access token."""
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(NoRedirect, urllib.request.HTTPCookieProcessor(jar))
    verifier = secrets.token_urlsafe(48)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    url = BASE + "/oauth2/authorize?" + urllib.parse.urlencode({
        "response_type": "code", "client_id": "lms-frontend", "redirect_uri": REDIRECT_URI,
        "scope": "openid profile email roles", "state": secrets.token_urlsafe(8),
        "code_challenge": challenge, "code_challenge_method": "S256",
    })

    def follow(request):
        for _ in range(8):
            try:
                response = opener.open(request, timeout=30)
                return response.url
            except urllib.error.HTTPError as e:
                if e.code not in (301, 302, 303):
                    raise
                location = urllib.parse.urljoin(BASE, e.headers["Location"])
                if location.startswith(REDIRECT_URI):
                    return location
                request = location
        raise RuntimeError("too many redirects")

    follow(url)  # sets the session cookie and lands on the login page
    form = urllib.parse.urlencode({"username": email, "password": password}).encode()
    final = follow(urllib.request.Request(BASE + "/login", data=form))
    code = urllib.parse.parse_qs(urllib.parse.urlparse(final).query).get("code")
    if not code:
        raise RuntimeError(f"no authorization code for {email}: wrong password or redirect URI")

    body = urllib.parse.urlencode({
        "grant_type": "authorization_code", "code": code[0], "redirect_uri": REDIRECT_URI,
        "client_id": "lms-frontend", "code_verifier": verifier,
    }).encode()
    request = urllib.request.Request(BASE + "/oauth2/token", data=body, headers={"Origin": "http://localhost:5173"})
    with urllib.request.urlopen(request, timeout=30) as response:
        global token_cors_origin
        token_cors_origin = response.headers.get("Access-Control-Allow-Origin")
        return json.load(response)["access_token"]


def claims(token):
    payload = token.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))


class Client:
    def __init__(self, token, tenant_header=None):
        self.token = token
        self.tenant_header = tenant_header

    def call(self, method, path, body=None, params=None):
        url = BASE + "/api" + path
        if params:
            url += "?" + urllib.parse.urlencode(params)
        headers = {"Authorization": "Bearer " + self.token, "Content-Type": "application/json"}
        if self.tenant_header:
            headers["X-Tenant-ID"] = self.tenant_header
        data = json.dumps(body).encode() if body is not None else None
        request = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                raw = response.read()
                return response.status, json.loads(raw) if raw[:1] in (b"{", b"[") else raw.decode()
        except urllib.error.HTTPError as e:
            raw = e.read()
            try:
                return e.code, json.loads(raw)
            except ValueError:
                return e.code, raw.decode(errors="replace")

    def get(self, path, **params):
        return self.call("GET", path, params=params or None)

    def post(self, path, body=None, **params):
        return self.call("POST", path, body, params or None)

    def data(self, method, path, body=None, **params):
        status, payload = self.call(method, path, body, params or None)
        if status >= 300 or not isinstance(payload, dict):
            raise RuntimeError(f"{method} {path} -> {status}: {str(payload)[:300]}")
        return payload.get("data")


def wait_for(description, probe, timeout=120, interval=2):
    deadline = time.time() + timeout
    while time.time() < deadline:
        result = probe()
        if result:
            return result
        time.sleep(interval)
    print(f"        timed out after {timeout}s waiting for {description}")
    return None


def make_pdf(paragraphs):
    """Writes a small multi-page PDF using nothing but the standard library."""
    objects = ["<< /Type /Catalog /Pages 2 0 R >>", None, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    kids = []
    for lines in paragraphs:
        escaped = [line.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)") for line in lines]
        text = "BT /F1 11 Tf 50 750 Td 14 TL " + " ".join(f"({line}) Tj T*" for line in escaped) + " ET"
        objects.append(f"<< /Length {len(text)} >>\nstream\n{text}\nendstream")
        content_ref = len(objects)
        objects.append(f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                       f"/Contents {content_ref} 0 R /Resources << /Font << /F1 3 0 R >> >> >>")
        kids.append(f"{len(objects)} 0 R")
    objects[1] = f"<< /Type /Pages /Kids [{' '.join(kids)}] /Count {len(kids)} >>"

    out = bytearray(b"%PDF-1.4\n")
    offsets = []
    for number, content in enumerate(objects, 1):
        offsets.append(len(out))
        out += f"{number} 0 obj\n{content}\nendobj\n".encode("latin-1")
    xref = len(out)
    out += f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode()
    out += "".join(f"{offset:010d} 00000 n \n" for offset in offsets).encode()
    out += f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode()
    return bytes(out)


def sample_pdf():
    filler = ("Encapsulation keeps state private behind methods. Inheritance reuses behaviour from a parent class. "
              "Polymorphism lets one call act differently by runtime type. Abstraction hides needless detail. ")
    words = (filler * 12).split()
    lines = [" ".join(words[i:i + 14]) for i in range(0, len(words), 14)]
    return make_pdf([
        ["Course notes: Object Oriented Programming"] + lines[:20],
        [SECRET_FACT + ", and students vote on its hat each term."] + lines[:15],
        lines,
    ])


def put_file(url, content, content_type):
    request = urllib.request.Request(url, data=content, method="PUT", headers={"Content-Type": content_type})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.status


def main():
    print(f"Target: {BASE}  run {RUN_ID}")

    section("Health and routing")
    with urllib.request.urlopen(BASE + "/actuator/health", timeout=15) as r:
        check("backend reports UP through the proxy", json.load(r).get("status") == "UP")
    with urllib.request.urlopen(BASE + "/.well-known/openid-configuration", timeout=15) as r:
        check("OIDC discovery reachable", json.load(r)["issuer"] == BASE)

    section("Login and roles (OAuth2 PKCE)")
    student_token = login("student@demo.com")
    instructor = Client(login("instructor@demo.com"))
    admin = Client(login("admin@demo.com"))
    student = Client(student_token)
    check("token endpoint allows the SPA's origin (CORS)", token_cors_origin == "http://localhost:5173", str(token_cors_origin))
    student_claims = claims(student_token)
    check("student token carries the STUDENT role", student_claims.get("roles") == ["STUDENT"])
    check("token is bound to its tenant", student_claims.get("tenant_id") == "tenant_demo")
    userinfo = urllib.request.Request(BASE + "/userinfo", headers={"Authorization": "Bearer " + student_token})
    with urllib.request.urlopen(userinfo, timeout=15) as r:
        check("userinfo works (the browser login calls it)", json.load(r).get("sub") == "student@demo.com")
    check("wrong password is rejected", _login_fails("student@demo.com", "not-the-password"))
    check("student blocked from admin API", student.get("/admin/users")[0] == 403)
    check("student blocked from creating courses", student.post("/courses", {"title": "x"})[0] == 403)
    check("instructor blocked from admin API", instructor.get("/admin/users")[0] == 403)
    status, users = admin.get("/admin/users")
    check("admin can list users", status == 200 and users["data"]["totalElements"] >= 3)
    check("password hashes are not exposed", "passwordHash" not in json.dumps(users))

    section("Course authoring and approval")
    course = instructor.data("POST", "/courses", {"title": f"Smoke Course {RUN_ID}", "description": "smoke",
                                                   "difficulty": "BEGINNER"})
    course_id = course["id"]
    module = instructor.data("POST", f"/courses/{course_id}/modules", {"title": "Module 1", "orderIndex": 0})
    lesson = lambda title, kind, order: instructor.data(
        "POST", f"/modules/{module['id']}/lessons",
        {"title": title, "contentType": kind, "contentText": "Hello", "orderIndex": order, "preview": False})
    text_lesson = lesson("Text lesson", "TEXT", 0)
    pdf_lesson = lesson("PDF notes", "PDF", 1)
    quiz_lesson = lesson("Quiz lesson", "QUIZ", 2)
    check("instructor built a course with text, PDF and quiz lessons", True)

    quiz = instructor.data("POST", f"/quizzes/by-lesson/{quiz_lesson['id']}", {
        "title": "Smoke quiz", "passingScore": 70, "timeLimitSeconds": 0, "maxAttempts": 0,
        "questions": [
            {"questionText": "2 + 2?", "options": [{"optionText": "4", "correct": True}, {"optionText": "5", "correct": False}]},
            {"questionText": "3 + 3?", "options": [{"optionText": "6", "correct": True}, {"optionText": "7", "correct": False}]},
        ]})
    check("instructor created a quiz", quiz["totalQuestions"] == 2)

    instructor.data("POST", f"/courses/{course_id}/publish")
    status, _ = student.get("/courses")
    pending = admin.data("GET", "/courses/pending")
    check("submitted course appears in admin review", any(c["id"] == course_id for c in pending))
    listed = student.data("GET", "/courses", search=RUN_ID)["content"]
    check("unapproved course is hidden from students", not listed)
    admin.data("POST", f"/courses/{course_id}/approve")
    listed = student.data("GET", "/courses", search=RUN_ID)["content"]
    check("approved course is visible to students", any(c["id"] == course_id for c in listed))

    section("PDF upload and RAG ingestion (Kafka -> Tika -> embeddings -> Qdrant)")
    upload = instructor.data("POST", f"/lessons/{pdf_lesson['id']}/upload-url",
                             filename="notes.pdf", contentType="application/pdf")
    check("presigned URL is for a browser-reachable host", "minio:9000" not in upload["uploadUrl"], upload["uploadUrl"][:60])
    check("PDF uploaded straight to object storage", put_file(upload["uploadUrl"], sample_pdf(), "application/pdf") == 200)
    instructor.data("POST", f"/lessons/{pdf_lesson['id']}/confirm-upload", objectKey=upload["objectKey"])

    def indexed():
        docs = instructor.data("GET", f"/v1/rag/materials/{course_id}")
        return next((d for d in docs if d["status"] in ("INDEXED", "FAILED")), None)

    doc = wait_for("document indexing", indexed)
    check("document was indexed", bool(doc) and doc["status"] == "INDEXED", str(doc))
    check("document was split into several chunks", bool(doc) and (doc.get("chunkCount") or 0) >= 3, str(doc and doc.get("chunkCount")))
    check("student blocked from triggering ingestion",
          student.post(f"/v1/rag/materials/{course_id}/ingest", minioKey=upload["objectKey"])[0] == 403)

    section("Enrollment, RAG doubt resolution and cache")
    enrollment = student.data("POST", f"/courses/{course_id}/enroll")
    check("student enrolled", enrollment["courseId"] == course_id)

    status, submitted = student.post("/v1/rag/doubts", {"courseId": course_id, "question": QUESTION})
    check("doubt accepted for async processing (202)", status == 202, f"{status} {submitted}")
    session_id = submitted["data"]["sessionId"] if status == 202 else None

    def resolved():
        session = student.data("GET", f"/v1/rag/doubts/{session_id}")
        return session if session["status"] != "PENDING" else None

    session = wait_for("doubt resolution", resolved, timeout=150) if session_id else None
    if session and session["status"] == "FAILED" and "GEMINI_API_KEY" in (session.get("errorMessage") or ""):
        check("missing key gives a clear failure, not a fake answer", True)
        skip("answer comes from the uploaded PDF", "no GEMINI_API_KEY in infra/.env")
        skip("repeat question served from Redis", "no GEMINI_API_KEY in infra/.env")
    else:
        check("doubt resolved", bool(session) and session["status"] == "RESOLVED", str(session and session.get("errorMessage")))
        answer = (session or {}).get("answerText") or ""
        check("answer comes from the uploaded PDF", "Quillon" in answer, answer[:200])
        sources = json.loads((session or {}).get("sourcesJson") or "[]")
        check("answer cites retrieved chunks, at most the top 5", 1 <= len(sources) <= 5, str(len(sources)))
        check("retrieved chunks include the fact", any("Quillon" in s.get("text", "") for s in sources))
        started = time.time()
        status, cached = student.post("/v1/rag/doubts", {"courseId": course_id, "question": QUESTION.upper() + "!!"})
        elapsed_ms = (time.time() - started) * 1000
        check("repeat question served from Redis (200, not 202)", status == 200 and "Quillon" in cached["data"].get("answer", ""), str(status))
        print(f"        cache-hit round trip: {elapsed_ms:.0f} ms")
        history = student.data("GET", "/v1/rag/doubts/my")
        check("doubt history includes both questions", len([h for h in history if h["courseId"] == course_id]) == 2)
    check("another student's doubt is not readable", session_id is None or
          Client(login("instructor@demo.com")).get(f"/v1/rag/doubts/{session_id}")[0] == 404)

    section("Quiz delivery")
    details = student.data("GET", f"/quizzes/by-lesson/{quiz_lesson['id']}")
    attempt = student.data("POST", f"/quizzes/{details['id']}/start")
    check("correct answers are not sent before submission", "correct" not in json.dumps(attempt["questions"]).lower().replace("correctanswers", ""))
    answers = {}
    # The test knows the correct option text from what it authored above
    right = {"2 + 2?": "4", "3 + 3?": "6"}
    for question in attempt["questions"]:
        answers[question["id"]] = next(o["id"] for o in question["options"] if o["optionText"] == right[question["questionText"]])
    result = student.data("POST", f"/quizzes/attempts/{attempt['attemptId']}/submit", {"answers": answers})
    check("quiz graded on the server", result["passed"] and result["scorePercent"] == 100.0, str(result.get("scorePercent")))
    status, _ = student.post(f"/quizzes/attempts/{attempt['attemptId']}/submit", {"answers": answers})
    check("an attempt cannot be submitted twice", status == 422, str(status))

    section("Lesson completion, gamification and certificate (Kafka consumers)")
    for item in (text_lesson, pdf_lesson, quiz_lesson):
        status, _ = student.post(f"/lessons/{item['id']}/complete")
    check("all lessons completed", status == 200, str(status))

    def has_certificate():
        certificates = student.data("GET", "/my/certificates")
        return next((c for c in certificates if c["courseId"] == course_id), None)

    certificate = wait_for("certificate generation", has_certificate, timeout=60)
    check("certificate issued on course completion", bool(certificate))
    if certificate:
        with urllib.request.urlopen(certificate["certificateUrl"], timeout=30) as r:
            check("certificate downloads as a real PDF", r.read(5) == b"%PDF-")
        with urllib.request.urlopen(certificate["qrCodeUrl"], timeout=30) as r:
            check("QR code image loads", r.read(8)[1:4] == b"PNG")
        with urllib.request.urlopen(f"{BASE}/public/verify/{certificate['verificationCode']}", timeout=30) as r:
            verified = json.load(r)["data"]
            check("public verification works without login", verified["courseId"] == course_id)

    points = wait_for("points", lambda: student.data("GET", "/my/points") or None, timeout=30)
    check("points awarded", (points or 0) >= 100, str(points))
    streak = student.data("GET", "/my/streak")
    check("streak recorded", streak["currentStreak"] >= 1, str(streak))
    badges = wait_for("badges", lambda: student.data("GET", "/my/badges") or None, timeout=30)
    check("badges earned", bool(badges))
    board = student.data("GET", "/leaderboard", period="ALL_TIME")
    me = student.data("GET", "/leaderboard/my-rank", period="ALL_TIME")
    check("student is on the leaderboard", any(e["studentName"] == "Demo Student" for e in board))
    check("my-rank returns a real rank", me["rank"] >= 1, str(me))
    check("weekly leaderboard has entries", bool(student.data("GET", "/leaderboard", period="WEEKLY")))

    section("Dashboard and other read endpoints")
    fresh = Client(login("student@acme.com"))
    for name, client, path in (
            ("recommendations", student, "/my/recommendations"),
            ("recommendations for a new student", fresh, "/my/recommendations"),
            ("recommendations from cache", student, "/my/recommendations"),
            ("enrollments", student, "/my/enrollments"),
            ("submissions", student, "/my/submissions"),
            ("profile", student, "/auth/me"),
            ("course search", student, "/search/courses?q=Smoke"),
            ("course leaderboard", student, f"/courses/{course_id}/leaderboard"),
            ("lesson discussions", student, f"/lessons/{text_lesson['id']}/discussions"),
            ("student analytics", student, "/analytics/student"),
            ("instructor analytics", instructor, "/analytics/instructor"),
    ):
        status, _ = client.get(path)
        check(f"{name} loads", status == 200, f"{path} -> {status}")
    content = student.data("GET", f"/lessons/{pdf_lesson['id']}/content-url")
    with urllib.request.urlopen(content["url"], timeout=30) as r:
        check("PDF lesson opens for the student", r.read(5) == b"%PDF-")

    section("Notifications")
    notifications = wait_for("notifications", lambda: student.data("GET", "/notifications") or None, timeout=30) or []
    titles = " | ".join(n["title"] for n in notifications)
    check("event-driven notifications delivered", "Enrollment Confirmed" in titles and "Quiz" in titles, titles[:160])
    check("RAG answer produced a notification", "doubt" in titles.lower() or skipped, titles[:160])
    unread = student.data("GET", "/notifications/unread")
    student.call("PATCH", "/notifications/read-all")
    check("mark-all-read clears unread", unread and not student.data("GET", "/notifications/unread"))

    section("Live sessions")
    live = instructor.data("POST", "/live-sessions", {"courseId": course_id, "title": "Smoke live",
                                                       "description": "d", "scheduledAt": "2030-01-01T10:00:00"})
    started_session = instructor.data("POST", f"/live-sessions/{live['id']}/start")
    check("instructor started a session with a room", started_session["status"] == "LIVE" and started_session["roomId"])
    check("student sees the live session", any(s["id"] == live["id"] for s in student.data("GET", "/live-sessions")))
    check("student blocked from starting sessions", student.post(f"/live-sessions/{live['id']}/start")[0] == 403)
    notified = wait_for("live notification", lambda: any(
        "Live class" in n["title"] for n in student.data("GET", "/notifications")), timeout=30)
    check("enrolled student notified the class is live", bool(notified))
    instructor.data("POST", f"/live-sessions/{live['id']}/end")
    check("ended session leaves the list", not any(s["id"] == live["id"] for s in student.data("GET", "/live-sessions")))

    section("Admin invite and assignment plagiarism check")
    invited_email = f"learner{RUN_ID}@demo.com"
    check("admin invited a new student", admin.post("/admin/users/invite", {"email": invited_email, "role": "STUDENT"})[0] == 200)
    temp_password = _invite_password(invited_email)
    second = None
    if temp_password:
        second = Client(login(invited_email, temp_password))
        check("invited user can log in with the emailed password", second.get("/my/points")[0] == 200)
    else:
        skip("invited user can log in", f"could not read email from {MAILHOG}")

    assignment = instructor.data("POST", f"/lessons/{text_lesson['id']}/assignments", {"title": "Essay", "description": "Write"})
    essay = "Encapsulation keeps object state private and exposes behaviour through a small public interface of methods"
    first_sub = student.data("POST", f"/assignments/{assignment['id']}/submit", {"textContent": essay})
    if second:
        copied = second.data("POST", f"/assignments/{assignment['id']}/submit", {"textContent": essay})

        def plagiarism_done():
            report = instructor.data("GET", f"/submissions/{copied['id']}/plagiarism-report")
            return report if report["plagiarismChecked"] else None

        report = wait_for("plagiarism check", plagiarism_done, timeout=60)
        check("identical submissions flagged by the plagiarism check",
              bool(report) and float(report["plagiarismScore"]) > 99, str(report))
    graded = instructor.data("PUT", f"/submissions/{first_sub['id']}/grade", {"score": 90, "feedback": "Good"})
    check("instructor graded a submission", float(graded["score"]) == 90)

    section("Tenant isolation")
    acme_token = login("student@acme.com")
    acme = Client(acme_token)
    check("second tenant's token is bound to its own schema", claims(acme_token)["tenant_id"] == "tenant_acme")
    check("other tenant cannot see this course", not acme.data("GET", "/courses", search=RUN_ID)["content"])
    spoofing = Client(acme_token, tenant_header="demo")
    check("X-Tenant-ID header cannot override the token's tenant",
          not spoofing.data("GET", "/courses", search=RUN_ID)["content"])
    status, payload = acme.get(f"/courses/{course_id}")
    check("other tenant cannot open this course by id", status == 404, str(status))
    status, _ = acme.post("/v1/rag/doubts", {"courseId": course_id, "question": QUESTION})
    check("other tenant cannot ask about this course", status == 404, str(status))

    print(f"\n{'=' * 60}")
    if failures:
        print(f"{len(failures)} FAILED:")
        for name in failures:
            print(f"  - {name}")
        return 1
    print("All checks passed." + (f" {len(skipped)} skipped." if skipped else ""))
    return 0


token_cors_origin = None


def _login_fails(email, password):
    try:
        login(email, password)
        return False
    except RuntimeError:
        return True


def _invite_password(email):
    """Reads the temporary password from the invitation in MailHog, the dev mail catcher."""
    def find():
        with urllib.request.urlopen(MAILHOG + "/api/v2/search?" + urllib.parse.urlencode(
                {"kind": "to", "query": email}), timeout=15) as r:
            items = json.load(r)["items"]
        return items[0]["Content"]["Body"] if items else None

    try:
        body = wait_for("invitation email", find, timeout=20)
    except OSError:
        return None
    if not body:
        return None
    lines = [line.strip() for line in body.replace("=\r\n", "").splitlines() if line.strip()]
    return next((line for line in lines if len(line) == 36 and line.count("-") == 4), None)


if __name__ == "__main__":
    sys.exit(main())
