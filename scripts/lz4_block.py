#!/usr/bin/env python3
"""Pure-Python LZ4 block decoder/encoder for the ES probe wire format.

Wire payload (authoritative, P1/lz4_flex ``compress_prepend_size``)::

    payload = LE u32 uncompressed_size + raw LZ4 block

There is *no* LZ4 frame header and no custom 4-byte block header: the
first four bytes are the little-endian uncompressed size, exactly as
``lz4_flex::compress_prepend_size`` emits.  The bytes after that are a
raw LZ4 block (https://github.com/lz4/lz4/blob/master/doc/format.md):

* sequence = token byte, [literal-length extension bytes],
  literals, LE u16 match offset, [match-length extension bytes]
* token high nibble = literal length (15 => extension bytes follow,
  each 0..255, 255 means "another extension byte follows")
* token low nibble = match length - 4 (15 => extension bytes follow
  *after* the 2-byte offset)
* the last sequence is literals-only: the block ends right after its
  literals, with no offset.  A match length code of 0 therefore means
  a 4-byte match when an offset follows; it only means "no match" for
  that terminating literals-only sequence (recognisable because the
  input is exhausted / the expected output size has been reached, and
  the decoder here always knows the expected size from the prepended
  LE u32).

This module previously invented a different 4-byte header (decompressed
size mod 2**24 plus a flag byte), read match-length extension bytes
*before* the offset, and treated a match-length code of 0 as "no
match".  Those three disagreements made it round-trip its own
literals-only encoder while failing on real lz4_flex output.  All
three are fixed here; ``lz4_block_compress_literals`` now emits the
real wire format (LE u32 size + one literals-only sequence), which
any conforming LZ4 block decoder can read.
"""

import struct
from typing import Optional, Tuple

# Magic number for the probe stream format ('EPR1', big-endian on wire).
STREAM_MAGIC = 0x45505231


# ---------------------------------------------------------------------------
# Varints (ULEB128) and zigzag -- shared with the record layer.
# ---------------------------------------------------------------------------

def decode_varint(data: bytes, offset: int = 0) -> Tuple[int, int]:
    """Decode an unsigned LEB128 varint. Returns (value, new_offset)."""
    result = 0
    shift = 0
    pos = offset
    while True:
        if pos >= len(data):
            raise ValueError("Unexpected end of data in varint")
        if shift >= 70:  # >10 bytes cannot be a u64 varint
            raise ValueError("Varint too long (>10 bytes)")
        byte = data[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if not (byte & 0x80):
            break
        shift += 7
    return result, pos


def encode_varint(value: int) -> bytes:
    """Encode a non-negative int as ULEB128."""
    if value < 0:
        raise ValueError("encode_varint requires a non-negative value")
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def zigzag_decode(varint: int) -> int:
    """Decode a zigzag-encoded signed integer from an unsigned varint."""
    return (varint >> 1) ^ (-(varint & 1))


def zigzag_encode(value: int) -> int:
    """Encode a signed int as a zigzag unsigned varint value."""
    return (value << 1) if value >= 0 else ((-value << 1) - 1)


def decode_zigzag_varint(data: bytes, offset: int = 0) -> Tuple[int, int]:
    """Decode a zigzag-encoded signed varint. Returns (value, new_offset)."""
    varint, pos = decode_varint(data, offset)
    return zigzag_decode(varint), pos


# ---------------------------------------------------------------------------
# Raw LZ4 block decoding.
# ---------------------------------------------------------------------------

class LZ4BlockDecoder:
    """Decodes one raw LZ4 block (no prepended size)."""

    def __init__(self, data: bytes, expected_size: Optional[int] = None):
        self.data = data
        self.pos = 0
        self.expected_size = expected_size

    def decode(self) -> bytes:
        output = bytearray()
        data = self.data
        expected = self.expected_size

        while self.pos < len(data):
            if expected is not None and len(output) >= expected:
                break
            token = data[self.pos]
            self.pos += 1
            lit_len_code = token >> 4
            match_len_code = token & 0x0F

            # Literal length (+ extension bytes, before the literals).
            lit_len = lit_len_code
            if lit_len_code == 15:
                while True:
                    if self.pos >= len(data):
                        raise ValueError("Truncated literal-length extension")
                    ext = data[self.pos]
                    self.pos += 1
                    lit_len += ext
                    if ext != 255:
                        break

            # Literals.
            if lit_len:
                if self.pos + lit_len > len(data):
                    raise ValueError(
                        "Literal length %d exceeds remaining input "
                        "(%d bytes at input offset %d)"
                        % (lit_len, len(data) - self.pos, self.pos))
                output.extend(data[self.pos:self.pos + lit_len])
                self.pos += lit_len

            # Terminating literals-only sequence: no offset follows.
            # (Also covers the empty-block token 0x00 at end of input,
            # and a final sequence whose match nibble is 0.)
            if self.pos >= len(data):
                break
            if expected is not None and len(output) >= expected:
                break

            # Match offset: 2 bytes LE, *before* any match-length
            # extension bytes.
            if self.pos + 2 > len(data):
                raise ValueError(
                    "Truncated match offset at input offset %d" % self.pos)
            offset = data[self.pos] | (data[self.pos + 1] << 8)
            self.pos += 2
            if offset == 0:
                raise ValueError(
                    "Match offset is zero at input offset %d" % (self.pos - 2))
            if offset > len(output):
                raise ValueError(
                    "Match offset %d exceeds available history %d "
                    "(input offset %d)" % (offset, len(output), self.pos - 2))

            # Match length: code + 4, plus extension bytes after offset.
            match_len = match_len_code + 4
            if match_len_code == 15:
                while True:
                    if self.pos >= len(data):
                        raise ValueError("Truncated match-length extension")
                    ext = data[self.pos]
                    self.pos += 1
                    match_len += ext
                    if ext != 255:
                        break

            start = len(output) - offset
            for i in range(match_len):
                output.append(output[start + i])

        if expected is not None and len(output) != expected:
            raise ValueError(
                "LZ4 size mismatch: prepended size says %d bytes, "
                "decoded %d bytes (stopped at input offset %d of %d)"
                % (expected, len(output), self.pos, len(data)))
        return bytes(output)


def lz4_decompress_raw(raw: bytes, expected_size: Optional[int] = None) -> bytes:
    """Decode a raw LZ4 block (no prepended size)."""
    return LZ4BlockDecoder(raw, expected_size).decode()


def lz4_block_decompress(block_data: bytes, is_stream: bool = True,
                         expected_size: Optional[int] = None) -> bytes:
    """Decompress a wire payload: LE u32 uncompressed_size + raw block.

    ``is_stream=False`` decodes a raw block with no prepended size
    (``expected_size`` may then be supplied explicitly).  An empty
    input decodes to b'' for convenience; any other input shorter
    than 4 bytes in stream mode is an error, as is a decoded-length
    mismatch against the prepended size or ``expected_size``.
    """
    if not block_data:
        return b''
    if is_stream:
        if len(block_data) < 4:
            raise ValueError(
                "LZ4 payload too short for LE u32 uncompressed_size: "
                "%d bytes" % len(block_data))
        prepended = struct.unpack('<I', block_data[:4])[0]
        if expected_size is not None and expected_size != prepended:
            raise ValueError(
                "LZ4 expected_size %d disagrees with prepended size %d"
                % (expected_size, prepended))
        return LZ4BlockDecoder(block_data[4:], prepended).decode()
    return LZ4BlockDecoder(block_data, expected_size).decode()


# Wire-format alias, named after the Rust lz4_flex call that produces it.
lz4_decompress_prepend_size = lz4_block_decompress


# ---------------------------------------------------------------------------
# Literals-only encoder (valid LZ4; used for tests/fixtures, not optimal).
# ---------------------------------------------------------------------------

def _raw_block_literals_only(data: bytes) -> bytes:
    """One literals-only sequence: token, [ext bytes], literals. No match."""
    if not data:
        return b'\x00'
    out = bytearray()
    lit_len = len(data)
    if lit_len < 15:
        out.append(lit_len << 4)
    else:
        out.append(0xF0)
        remaining = lit_len - 15
        while remaining >= 255:
            out.append(255)
            remaining -= 255
        out.append(remaining)
    out.extend(data)
    return bytes(out)


def lz4_block_compress_literals(data: bytes) -> bytes:
    """Encode ``data`` as a wire payload: LE u32 size + raw LZ4 block.

    The block is a single literals-only sequence, so it grows the
    input slightly, but it is a conforming LZ4 block: any standard
    decoder (lz4_flex included) reads it, and ``lz4_block_decompress``
    reads it back.  This replaces the old invented 4-byte header.
    """
    return struct.pack('<I', len(data)) + _raw_block_literals_only(data)


# lz4_flex's compress_prepend_size, minus actual match finding.
lz4_compress_prepend_size = lz4_block_compress_literals


def generate_test_vectors():
    """(compressed_wire_payload, original) pairs for round-trip checks."""
    cases = [b'', b'a', b'hello', b'hello world, this is a test',
             b'x' * 100, b'x' * 256, bytes(range(256)),
             bytes(range(256)) * 3]
    return [(lz4_block_compress_literals(d), d) for d in cases]


if __name__ == '__main__':
    import sys

    if len(sys.argv) > 1 and sys.argv[1] == '--test':
        test_data = [b'', b'a', b'hello', b'hello world', b'x' * 100,
                     b'x' * 256, bytes(range(256)), b'y' * 5000]
        # Hand-built match vector (independent of the encoder above):
        # prepend 30, token 0x1F, lit 'x', offset 1, match ext 10
        # => 'x' + 29 copied bytes = 30 x's.  Extension bytes must be
        # read *after* the offset.
        match_vector = struct.pack('<I', 30) + b'\x1fx\x01\x00\x0a'
        cases = [(d, lz4_block_compress_literals(d)) for d in test_data]
        cases.append((b'x' * 30, match_vector))
        all_pass = True
        for data, compressed in cases:
            try:
                decompressed = lz4_block_decompress(compressed)
                ok = decompressed == data
            except Exception as e:
                print("  ERROR: %d bytes: %s" % (len(data), e))
                all_pass = False
                continue
            print("  %s: %d bytes -> %d bytes"
                  % ("PASS" if ok else "FAIL", len(data), len(compressed)))
            all_pass = all_pass and ok
        print("\nAll tests %s" % ("PASSED" if all_pass else "FAILED"))
        sys.exit(0 if all_pass else 1)
    elif len(sys.argv) > 1:
        data = bytes.fromhex(sys.argv[1])
        print("Input: %s" % data.hex())
        try:
            result = lz4_block_decompress(data)
            print("Output: %s" % result.hex())
            print("Output length: %d" % len(result))
        except Exception as e:
            print("Error: %s" % e)
            sys.exit(1)
    else:
        print("Usage: python lz4_block.py --test")
        print("       python lz4_block.py <hex wire payload>")
