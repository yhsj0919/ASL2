"""Run on a separate IPv6 host against the packet acceptance service."""
import argparse
import ipaddress
import socket


def check(address):
    for attempt in range(2):
        for kind, port in ((socket.SOCK_STREAM, 38204), (socket.SOCK_DGRAM, 38205)):
            with socket.socket(socket.AF_INET6, kind) as client:
                client.settimeout(5)
                client.connect((str(address), port))
                if kind == socket.SOCK_DGRAM:
                    client.send(b"ping")
                    reply = client.recv(32)
                else:
                    with client.makefile("rb") as stream:
                        reply = stream.read(4)
                if reply != b"pong":
                    raise RuntimeError(f"{port} unexpected response {reply!r}")
                print(f"IPv6 pong {address} {port} {attempt}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("address", type=ipaddress.IPv6Address)
    check(parser.parse_args().address)
