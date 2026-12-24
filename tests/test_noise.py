"""Check the handshake against an independent implementation."""

from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
from noise.connection import Keypair, NoiseConnection
import pytest

from custom_components.ble_guest_access.noise import (
    PROLOGUE,
    PROTOCOL_NAME,
    Handshake,
    NoiseError,
)


@pytest.mark.parametrize("ours_starts", [True, False])
def test_interoperates_with_noiseprotocol(ours_starts):
    """Our side talks to the noiseprotocol library in both roles."""
    phone, house = X25519PrivateKey.generate(), X25519PrivateKey.generate()
    public = house.public_key().public_bytes_raw()
    other = NoiseConnection.from_name(PROTOCOL_NAME)
    other.set_prologue(PROLOGUE)
    if ours_starts:
        ours = Handshake(phone, remote_static=public)
        other.set_as_responder()
        mine = house
    else:
        ours = Handshake(house)
        other.set_as_initiator()
        other.set_keypair_from_public_bytes(Keypair.REMOTE_STATIC, public)
        mine = phone
    other.set_keypair_from_private_bytes(Keypair.STATIC, mine.private_bytes_raw())
    other.start_handshake()
    if ours_starts:
        assert other.read_message(ours.write_message(b"1")) == b"1"
        assert ours.read_message(bytes(other.write_message(b"2"))) == b"2"
        assert other.read_message(ours.write_message(b"3")) == b"3"
    else:
        assert ours.read_message(bytes(other.write_message(b"1"))) == b"1"
        assert other.read_message(ours.write_message(b"2")) == b"2"
        assert ours.read_message(bytes(other.write_message(b"3"))) == b"3"
        assert ours.remote_static == phone.public_key().public_bytes_raw()
    sending, receiving = ours.split()
    for text in (b"first", b"second"):
        assert other.decrypt(sending.encrypt(text)) == text
        assert receiving.decrypt(bytes(other.encrypt(text))) == text


def test_phone_rejects_a_fake_house():
    """A house without the private key from the QR code cannot answer."""
    real, fake = X25519PrivateKey.generate(), X25519PrivateKey.generate()
    phone = Handshake(
        X25519PrivateKey.generate(), remote_static=real.public_key().public_bytes_raw()
    )
    with pytest.raises(NoiseError):
        Handshake(fake).read_message(phone.write_message())


def test_rejects_garbage():
    """Short, random and low-order input raises NoiseError."""
    for message in (b"", bytes(48), b"\x05" * 48):
        with pytest.raises(NoiseError):
            Handshake(X25519PrivateKey.generate()).read_message(message)
