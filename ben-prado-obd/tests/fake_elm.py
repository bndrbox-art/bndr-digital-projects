#!/usr/bin/env python3
"""خادم ELM327 وهمي للاختبارات: قيم معروفة من مواصفة OBD-II + ردود مشوهة مقصودة."""
import socket, sys, threading

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 45678
LOG = open(sys.argv[2], "a") if len(sys.argv) > 2 else None

def respond(cmd):
    # ردود مشوهة مقصودة لبعض PIDs الإضافية فقط (الأساسية سليمة)
    malformed = {
        "010F": "NO DATA",
        "0114": "SEARCHING...\rNO DATA",
        "010B": "??GARBAGE!!",
        "0115": "UNABLE TO CONNECT",
        "0116": "41 16",
    }
    if cmd in malformed:
        return malformed[cmd]
    if cmd == "ATZ":
        return "ELM327 v1.5"
    if cmd.startswith("AT"):
        return "OK"
    if cmd == "ATRV":
        return "14.1V"
    if cmd in ("0100", "0120", "0140", "0160"):
        return f"41 {cmd[2:]} FF FF FF FF"
    table = {
        "010C": "41 0C 1A F8",  # 1726 rpm
        "010D": "41 0D 50",     # 80 km/h
        "0105": "41 05 7B",     # 83 C
        "0110": "41 10 02 58",  # 6.00 g/s
        "0106": "41 06 82",     # +1.5625%
        "0107": "41 07 7E",     # -1.5625%
        "0111": "41 11 66",     # 40%
        "03": "43 02 01 71 03 00",  # CAN count=2: P0171 P0300
        "04": "44",
        "21D9": "61 D9 82",
    }
    if cmd in table:
        return table[cmd]
    if cmd.startswith("01"):
        return f"41 {cmd[2:]} 80 00"
    return "NO DATA"

def handle(c):
    buf = b""
    try:
        while True:
            data = c.recv(512)
            if not data:
                break
            buf += data
            while b"\r" in buf:
                line, buf = buf.split(b"\r", 1)
                cmd = line.decode("ascii", "ignore").strip().upper()
                if not cmd:
                    continue
                if LOG:
                    LOG.write(cmd + "\n"); LOG.flush()
                c.sendall((respond(cmd) + "\r>").encode())
    except OSError:
        pass
    finally:
        c.close()

srv = socket.socket()
srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
srv.bind(("127.0.0.1", PORT))
srv.listen(5)
print("ready", flush=True)
while True:
    c, _ = srv.accept()
    threading.Thread(target=handle, args=(c,), daemon=True).start()
