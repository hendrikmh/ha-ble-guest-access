"""Split messages into Bluetooth packets.

Each packet starts with one byte: 1 if more packets follow, 0 for the last one.
"""

from __future__ import annotations

from collections.abc import Iterator

MAX_MESSAGE_SIZE = 32 * 1024

_LAST = 0
_MORE = 1


class FramingError(Exception):
    """The peer sent a malformed or oversized message."""


def split(message: bytes, packet_size: int) -> Iterator[bytes]:
    """Yield the packets of a message."""
    chunk = packet_size - 1
    for start in range(0, len(message), chunk):
        last = start + chunk >= len(message)
        yield bytes([_LAST if last else _MORE]) + message[start : start + chunk]


class Reassembler:
    """Join packets back into messages."""

    def __init__(self) -> None:
        """Initialize without a partial message."""
        self._buffer = bytearray()

    def feed(self, packet: bytes) -> bytes | None:
        """Add a packet and return the message if it is complete."""
        if len(packet) < 2 or packet[0] not in (_LAST, _MORE):
            raise FramingError("malformed packet")
        self._buffer += packet[1:]
        if len(self._buffer) > MAX_MESSAGE_SIZE:
            raise FramingError("message is too long")
        if packet[0] == _MORE:
            return None
        message = bytes(self._buffer)
        self._buffer.clear()
        return message
