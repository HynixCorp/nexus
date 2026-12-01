#!/usr/bin/env python3
"""Query Minecraft Java status with a virtual hostname and a separate TCP address."""

import argparse
import json
import socket
import struct
import sys

MAX_PACKET = 1024 * 1024


def varint(value):
    encoded = bytearray()
    while value >= 128:
        encoded.append((value & 127) | 128)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def read_exact(stream, length):
    data = stream.read(length)
    if len(data) != length:
        raise ValueError("truncated status response")
    return data


def read_varint(stream):
    value = 0
    for shift in range(0, 32, 7):
        byte = read_exact(stream, 1)[0]
        value |= (byte & 127) << shift
        if byte < 128:
            return value
    raise ValueError("invalid Minecraft VarInt")


def text_component(component):
    if isinstance(component, str):
        return component
    if isinstance(component, list):
        return "".join(map(text_component, component))
    if isinstance(component, dict):
        return text_component(component.get("text", "")) + text_component(component.get("extra", []))
    raise ValueError("invalid status description")


def ping(address, port, hostname, protocol):
    hostname = hostname.encode("utf-8")
    handshake = b"\x00" + varint(protocol) + varint(len(hostname)) + hostname
    handshake += struct.pack(">H", port) + b"\x01"  # Next state: status.
    with socket.create_connection((address, port), timeout=5) as connection:
        connection.sendall(varint(len(handshake)) + handshake + b"\x01\x00")
        with connection.makefile("rb") as stream:
            packet_length = read_varint(stream)
            if not 2 <= packet_length <= MAX_PACKET or read_varint(stream) != 0:
                raise ValueError("invalid status packet")
            length = read_varint(stream)
            if packet_length != 1 + len(varint(length)) + length:
                raise ValueError("invalid status response length")
            return json.loads(read_exact(stream, length))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("hostname", help="virtual hostname sent in the handshake")
    parser.add_argument("--address", default="127.0.0.1")
    parser.add_argument("--port", default=25565, type=int)
    parser.add_argument("--protocol", default=777, type=int)
    args = parser.parse_args()
    try:
        status = ping(args.address, args.port, args.hostname, args.protocol)
        print(text_component(status["description"]))
    except (OSError, ValueError, KeyError) as error:
        sys.exit(f"Status ping to {args.hostname} via {args.address}:{args.port}: {error}")


if __name__ == "__main__":
    main()
