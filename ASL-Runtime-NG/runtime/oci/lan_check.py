"""Run on a second LAN device with the three values printed after LAN_READY."""

import ipaddress
import socket
import sys
import time
import uuid


def check(host, port, nonce):
    address = (str(ipaddress.IPv4Address(host)), int(port))
    expected = str(uuid.UUID(nonce)).encode()
    with socket.create_connection(address, 3) as conn:
        conn.shutdown(socket.SHUT_WR)
        with conn.makefile("rb") as stream:
            if stream.readline(128).strip() != expected:
                raise ValueError("TCP marker mismatch")
    print("TCP OK")
    # The fixture starts the UDP listener after the TCP listener exits.
    time.sleep(0.5)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as conn:
        conn.settimeout(2)
        conn.connect(address)
        for _ in range(4):
            conn.send(b"probe\n")
            try:
                data = conn.recv(512)
            except socket.timeout:
                continue
            if data.strip() != expected:
                raise ValueError("UDP marker mismatch")
            print("UDP OK")
            return
        raise TimeoutError("no UDP reply")


if __name__ == "__main__":
    check(*sys.argv[1:])
