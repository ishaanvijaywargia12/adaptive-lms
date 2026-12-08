#!/usr/bin/env python3
"""Shows that uploads survive the ingestion-service being down. Needs the Compose stack and Python 3.

    python3 infra/scripts/ingestion_decoupling_check.py

1. Builds a course with PDF lessons and enrolls the demo student (through the public API).
2. Stops the lms-ingestion-service container, then uploads the PDFs.
3. Checks the documents stay queued (UPLOADED) and the requests wait in Kafka as consumer lag.
4. Starts the service again and times how long until every document is INDEXED.
5. Asks a doubt whose answer is only in the new PDFs, to show the queued chunks are searchable.

Prints the measured timings. Exits non-zero if any check fails.
"""
import subprocess
import sys
import time
import urllib.request

import smoke_test as st

CONTAINER = "lms-ingestion-service"
GROUP = "lms-rag-ingestion-group"
READINESS = "http://localhost:8081/actuator/health/readiness"
DOCS = 3
FACT = "The lab's centrifuge is nicknamed Marigold and spins at 4200 rpm"
QUESTION = "What is the lab centrifuge nicknamed, and how fast does it spin?"


def docker(*args):
    return subprocess.run(["docker", *args], check=True, capture_output=True, text=True).stdout


def consumer_lag():
    """Total lag of the ingestion consumer group on the request topic, from Kafka itself.

    A partition the group has never committed shows "-" for its offset; the consumer starts it
    at the beginning (auto-offset-reset: earliest), so its lag is the log-end offset.
    """
    out = docker("exec", "lms-kafka", "kafka-consumer-groups", "--bootstrap-server", "localhost:9092",
                 "--describe", "--group", GROUP)
    lag = 0
    for line in out.splitlines():
        cols = line.split()
        if len(cols) >= 6 and cols[1] == "lms.rag.document.ingestion.requested" and cols[4].isdigit():
            committed = int(cols[3]) if cols[3].isdigit() else 0
            lag += int(cols[4]) - committed
    return lag


def ready():
    try:
        with urllib.request.urlopen(READINESS, timeout=2) as r:
            return r.status == 200
    except OSError:
        return False


def main():
    run = st.RUN_ID
    instructor = st.Client(st.login("instructor@demo.com"))
    admin = st.Client(st.login("admin@demo.com"))
    student = st.Client(st.login("student@demo.com"))

    print("Setting up a course with", DOCS, "PDF lessons")
    course_id = instructor.data("POST", "/courses", {"title": f"Decoupling {run}", "description": "decoupling check",
                                                     "difficulty": "BEGINNER"})["id"]
    module = instructor.data("POST", f"/courses/{course_id}/modules", {"title": "Module 1", "orderIndex": 0})
    lessons = [instructor.data("POST", f"/modules/{module['id']}/lessons",
                               {"title": f"Notes {i}", "contentType": "PDF", "contentText": "PDF",
                                "orderIndex": i, "preview": False}) for i in range(DOCS)]
    instructor.data("POST", f"/courses/{course_id}/publish")
    admin.data("POST", f"/courses/{course_id}/approve")
    student.data("POST", f"/courses/{course_id}/enroll")

    filler = ("Centrifugation separates components by density. Pellets form at the bottom of the tube. "
              "Balance opposing tubes before every run. ") * 10
    words = filler.split()
    lines = [" ".join(words[i:i + 14]) for i in range(0, len(words), 14)]

    print(f"Stopping {CONTAINER}")
    docker("stop", CONTAINER)
    lag_before = consumer_lag()

    for i, lesson in enumerate(lessons):
        pdf = st.make_pdf([[f"Lab manual part {i + 1}"] + lines, ([FACT + "."] if i == 0 else []) + lines[:10]])
        upload = instructor.data("POST", f"/lessons/{lesson['id']}/upload-url",
                                 filename=f"lab-{i}.pdf", contentType="application/pdf")
        st.put_file(upload["uploadUrl"], pdf, "application/pdf")
        instructor.data("POST", f"/lessons/{lesson['id']}/confirm-upload", objectKey=upload["objectKey"])
    uploaded_at = time.time()

    time.sleep(15)
    docs = instructor.data("GET", f"/v1/rag/materials/{course_id}")
    queued = [d for d in docs if d["status"] == "UPLOADED"]
    lag_down = consumer_lag()
    st.check(f"all {DOCS} uploads accepted while the service is down", len(docs) == DOCS, str(len(docs)))
    st.check("documents stay queued (UPLOADED) while it is down", len(queued) == DOCS, str([d["status"] for d in docs]))
    st.check("requests wait in Kafka as consumer lag", lag_down - lag_before == DOCS, f"{lag_before} -> {lag_down}")

    print(f"Starting {CONTAINER}")
    started_at = time.time()
    docker("start", CONTAINER)
    st.wait_for("readiness", ready, timeout=180, interval=1)
    ready_at = time.time()

    def all_indexed():
        current = instructor.data("GET", f"/v1/rag/materials/{course_id}")
        done = [d for d in current if d["status"] in ("INDEXED", "FAILED")]
        return current if len(done) == DOCS else None

    final = st.wait_for("indexing after restart", all_indexed, timeout=300, interval=1)
    indexed_at = time.time()
    st.check("every queued document indexed after restart",
             bool(final) and all(d["status"] == "INDEXED" for d in final), str(final and [d["status"] for d in final]))
    st.check("consumer lag back to zero", consumer_lag() == 0)

    status, submitted = student.post("/v1/rag/doubts", {"courseId": course_id, "question": QUESTION})
    session_id = submitted["data"]["sessionId"] if status == 202 else None

    def resolved():
        session = student.data("GET", f"/v1/rag/doubts/{session_id}")
        return session if session["status"] != "PENDING" else None

    session = st.wait_for("doubt resolution", resolved, timeout=150) if session_id else None
    answer = (session or {}).get("answerText") or ""
    st.check("doubt answered from a document indexed after the restart",
             bool(session) and session["status"] == "RESOLVED" and "Marigold" in answer and "4200" in answer,
             (session or {}).get("errorMessage") or answer[:200])

    print("\nMeasured")
    print(f"  documents queued while down        {DOCS}")
    print(f"  consumer lag while down            {lag_down - lag_before}")
    print(f"  time down after last upload        {started_at - uploaded_at:.1f} s")
    print(f"  restart -> ready                   {ready_at - started_at:.1f} s")
    print(f"  restart -> all {DOCS} indexed          {indexed_at - started_at:.1f} s (poll interval 1 s)")
    print(f"  chunks indexed                     {sum((d.get('chunkCount') or 0) for d in (final or []))}")

    if st.failures:
        print(f"\n{len(st.failures)} FAILED: {st.failures}")
        return 1
    print("\nAll checks passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
