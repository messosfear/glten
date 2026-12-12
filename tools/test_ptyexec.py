#!/usr/bin/env python3
"""Functional test for the native PTY helper.

The same ptyexec.c that ships in the APK is compiled for the host and driven
like the app drives it: bytes on stdin/stdout, resize and kill on the abstract
control socket. This is the only way to exercise the PTY contract without a
device.

    python3 tools/test_ptyexec.py [--cc cc]
"""

import argparse
import os
import socket
import subprocess
import sys
import tempfile
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
SOURCE = os.path.join(HERE, "..", "app", "src", "main", "cpp", "ptyexec.c")

results = []


def check(label, ok, detail=""):
    results.append((label, ok))
    line = ("PASS " if ok else "FAIL ") + label
    if detail and not ok:
        line += " :: " + detail.strip().replace("\r", "")
    print(line)


def control_name(tag):
    return "psx-%d-%s-%d" % (os.getpid(), tag, int(time.time() * 1000) % 100000)


def connect(name, timeout=3.0):
    """Connects to the abstract unix socket ptyexec listens on."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        client = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        try:
            client.connect("\0" + name)
            return client
        except OSError:
            client.close()
            time.sleep(0.02)
    return None


class Run:
    def __init__(self, argv, feed=b"", delay=0.4):
        self.process = subprocess.Popen(
            argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, bufsize=0)
        self.output = bytearray()
        self.lock = threading.Lock()
        threading.Thread(target=self._read, daemon=True).start()
        if feed:
            time.sleep(delay)
            self.write(feed)

    def _read(self):
        while True:
            chunk = self.process.stdout.read(4096)
            if not chunk:
                return
            with self.lock:
                self.output.extend(chunk)

    def write(self, data):
        try:
            self.process.stdin.write(data)
            self.process.stdin.flush()
        except OSError:
            pass

    def text(self):
        with self.lock:
            return self.output.decode("utf-8", "replace")

    def wait_for(self, needle, timeout=8.0):
        deadline = time.time() + timeout
        while time.time() < deadline:
            if needle in self.text():
                return True
            time.sleep(0.05)
        return False

    def finish(self, timeout=8.0):
        try:
            return self.process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()
            return "timeout"


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--cc", default="cc")
    options = parser.parse_args()

    binary = os.path.join(tempfile.mkdtemp(prefix="ptyexec-"), "ptyexec")
    subprocess.run([options.cc, "-O2", "-Wall", "-Wextra", "-Werror",
                    "-o", binary, SOURCE], check=True)

    run = Run([binary, "24", "80", control_name("tty"),
               "/bin/sh", "-c", "test -t 0 && echo IS_TTY; tty"])
    run.wait_for("IS_TTY")
    code = run.finish()
    check("child gets a controlling tty",
          "IS_TTY" in run.text() and "/dev/pts/" in run.text(), run.text())
    check("exit code 0 propagates", code == 0, str(code))

    run = Run([binary, "24", "80", control_name("echo"), "/bin/sh"],
              feed=b"echo hello-$((1+1))\nexit\n")
    run.wait_for("hello-2")
    code = run.finish()
    check("interactive command round trip", "hello-2" in run.text(), run.text())
    check("shell exit propagates", code == 0, str(code))

    run = Run([binary, "33", "99", control_name("size"), "/bin/sh"],
              feed=b"stty size\nexit\n")
    run.wait_for("33 99")
    run.finish()
    check("initial winsize applied (33x99)", "33 99" in run.text(), run.text())

    name = control_name("resize")
    run = Run([binary, "24", "80", name, "/bin/sh"], delay=0.1)
    control = connect(name)
    if control is not None:
        control.sendall(b"resize 40 120\n")
        time.sleep(0.2)
        run.write(b"stty size\nexit\n")
        run.wait_for("40 120")
        control.close()
    run.finish()
    check("resize over control socket (40x120)",
          control is not None and "40 120" in run.text(), run.text())

    name = control_name("kill")
    run = Run([binary, "24", "80", name, "/bin/sleep", "300"], delay=0.1)
    control = connect(name)
    if control is not None:
        control.sendall(b"kill\n")
        control.close()
    code = run.finish(timeout=6)
    check("kill terminates the child (137)", code == 137, str(code))

    run = Run([binary, "24", "80", control_name("eof"), "/bin/cat"])
    run.process.stdin.close()
    code = run.finish(timeout=6)
    check("stdin EOF logs the shell out", code == 0, str(code))

    run = Run([binary, "24", "80", control_name("bad"), "/nonexistent/program"])
    code = run.finish(timeout=6)
    check("missing program exits 127", code == 127, str(code))
    check("missing program is reported", "cannot execute" in run.text(), run.text())

    failed = [label for label, ok in results if not ok]
    print("\n%d/%d passed" % (len(results) - len(failed), len(results)))
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
