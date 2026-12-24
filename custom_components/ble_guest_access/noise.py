"""Noise_XK_25519_ChaChaPoly_SHA256, see https://noiseprotocol.org/noise.html.

The phone is the initiator and knows the house's public key from the QR code:

    <- s
    ...
    -> e, es
    <- e, ee
    -> s, se
"""

from __future__ import annotations

import hashlib
import hmac

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey,
    X25519PublicKey,
)
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305

PROTOCOL_NAME = b"Noise_XK_25519_ChaChaPoly_SHA256"  # exactly 32 bytes
PROLOGUE = b"ble-guest-access/1"
KEY_SIZE = 32
TAG_SIZE = 16


class NoiseError(Exception):
    """The peer sent something that does not authenticate."""


class CipherState:
    """One direction of an encrypted channel."""

    def __init__(self, key: bytes) -> None:
        """Initialize with a fresh key."""
        self._aead = ChaCha20Poly1305(key)
        self._counter = 0

    def _nonce(self) -> bytes:
        nonce = bytes(4) + self._counter.to_bytes(8, "little")
        self._counter += 1
        return nonce

    def encrypt(self, plaintext: bytes, associated_data: bytes = b"") -> bytes:
        """Encrypt the next message."""
        return self._aead.encrypt(self._nonce(), plaintext, associated_data)

    def decrypt(self, ciphertext: bytes, associated_data: bytes = b"") -> bytes:
        """Decrypt the next message; replayed or reordered ones fail."""
        try:
            return self._aead.decrypt(self._nonce(), ciphertext, associated_data)
        except (InvalidTag, ValueError) as err:
            raise NoiseError("message does not authenticate") from err


def _hkdf(chaining_key: bytes, material: bytes) -> tuple[bytes, bytes]:
    temp = hmac.digest(chaining_key, material, "sha256")
    first = hmac.digest(temp, b"\x01", "sha256")
    return first, hmac.digest(temp, first + b"\x02", "sha256")


class Handshake:
    """One side of the handshake. Call write_message and read_message in turn."""

    def __init__(
        self,
        static: X25519PrivateKey,
        *,
        remote_static: bytes | None = None,
        ephemeral: X25519PrivateKey | None = None,
    ) -> None:
        """Initialize; passing remote_static makes this side the initiator.

        ephemeral is for test vectors only.
        """
        self._initiator = remote_static is not None
        self._static = static
        self._ephemeral = ephemeral or X25519PrivateKey.generate()
        self.remote_static = remote_static
        self._remote_ephemeral = b""
        self._chaining_key = self._hash = PROTOCOL_NAME
        self._cipher: CipherState | None = None
        self._step = 0
        self._mix_hash(PROLOGUE)
        self._mix_hash(remote_static or static.public_key().public_bytes_raw())

    def write_message(self, payload: bytes = b"") -> bytes:
        """Create the next handshake message."""
        step = self._next_step(writing=True)
        if step == 2:
            message = self._encrypt(self._static.public_key().public_bytes_raw())
            self._mix_dh(self._static, self._remote_ephemeral)
        else:
            message = self._ephemeral.public_key().public_bytes_raw()
            self._mix_hash(message)
            self._mix_dh(
                self._ephemeral,
                self.remote_static if step == 0 else self._remote_ephemeral,
            )
        return message + self._encrypt(payload)

    def read_message(self, message: bytes) -> bytes:
        """Verify the next handshake message and return its payload."""
        step = self._next_step(writing=False)
        key_size = KEY_SIZE + (TAG_SIZE if step == 2 else 0)
        if len(message) < key_size + TAG_SIZE:
            raise NoiseError("handshake message is too short")
        key, rest = message[:key_size], message[key_size:]
        if step == 2:
            self.remote_static = self._decrypt(key)
            self._mix_dh(self._ephemeral, self.remote_static)
        else:
            self._remote_ephemeral = key
            self._mix_hash(key)
            self._mix_dh(self._static if step == 0 else self._ephemeral, key)
        return self._decrypt(rest)

    def split(self) -> tuple[CipherState, CipherState]:
        """Return the (sending, receiving) ciphers of the finished handshake."""
        if self._step != 3:
            raise RuntimeError("handshake is not finished")
        first, second = _hkdf(self._chaining_key, b"")
        if self._initiator:
            return CipherState(first), CipherState(second)
        return CipherState(second), CipherState(first)

    def _next_step(self, *, writing: bool) -> int:
        step = self._step
        if step > 2 or writing != ((step % 2 == 0) == self._initiator):
            raise RuntimeError("handshake message out of turn")
        self._step += 1
        return step

    def _mix_hash(self, data: bytes) -> None:
        self._hash = hashlib.sha256(self._hash + data).digest()

    def _mix_dh(self, private: X25519PrivateKey, public: bytes | None) -> None:
        assert public is not None
        try:
            shared = private.exchange(X25519PublicKey.from_public_bytes(public))
        except ValueError as err:
            raise NoiseError("invalid public key") from err
        self._chaining_key, key = _hkdf(self._chaining_key, shared)
        self._cipher = CipherState(key)

    def _encrypt(self, plaintext: bytes) -> bytes:
        assert self._cipher is not None
        ciphertext = self._cipher.encrypt(plaintext, self._hash)
        self._mix_hash(ciphertext)
        return ciphertext

    def _decrypt(self, ciphertext: bytes) -> bytes:
        assert self._cipher is not None
        plaintext = self._cipher.decrypt(ciphertext, self._hash)
        self._mix_hash(ciphertext)
        return plaintext
