import base64
import json

F = [
    1116352408,
    1899447441,
    3049323471,
    3921009573,
    961987163,
    1508970993,
    2453635748,
    2870763221,
    3624381080,
    310598401,
    607225278,
    1426881987,
    1925078388,
    2162078206,
    2614888103,
    3248222580,
]

MAGIC = [109, 118, 109, 49]  # "mv19"
GOLDEN = 0x9E3779B9  # 2654435769


def mask32(x):
    return x & 0xFFFFFFFF


def splitmix32(x):
    x = mask32(x)
    x ^= x >> 16
    x = mask32(x * 2246822507)
    x ^= x >> 13
    x = mask32(x * 3266489909)
    x ^= x >> 16
    return mask32(x)


def rotl(x, n):
    x = mask32(x)
    n &= 31
    if n == 0:
        return x
    return mask32((x << n) | (x >> (32 - n)))


def fnv1a(s):
    h = 2166136261
    for c in s:
        h = mask32(mask32(h ^ ord(c)) * 16777619)
    return splitmix32(h)


def build_mixer(seed, media_id):
    a = splitmix32(fnv1a(seed) ^ splitmix32(mask32(int(media_id) ^ GOLDEN)))
    s = [None] * 61
    for e in range(8):
        t = a % 61
        a = rotl(mask32(a + GOLDEN), 7 + (7 & e))
        s[t] = mask32(a ^ splitmix32(a))
        a = splitmix32(mask32(a + t))
    acc = splitmix32(mask32(2779096485 ^ a))
    return s, acc


def generate_keystream(mixer, acc, length):
    slot_set = {i for i, v in enumerate(mixer) if v is not None}
    state = mixer[:]
    cur_acc = acc
    out = bytearray()
    counter = 0

    while len(out) < length:
        n = cur_acc % 61
        i = -1 if n in slot_set else 0
        l_val = state[n] if state[n] is not None else 0

        mix = mask32(GOLDEN * (counter + 1))
        a_val = mask32(l_val ^ mix)
        d_val = mask32(mask32(cur_acc ^ a_val) | mask32(cur_acc & a_val & i))

        d_val = mask32(
            rotl(mask32(d_val + cur_acc), 31 & n) ^ rotl(cur_acc, 31 & mask32(n * 7))
        )

        cur_acc = splitmix32(mask32(d_val + GOLDEN))

        state[n] = cur_acc
        slot_set.add(n)

        out.append(cur_acc & 0xFF)
        if len(out) >= length:
            break
        out.append((cur_acc >> 8) & 0xFF)
        if len(out) >= length:
            break
        out.append((cur_acc >> 16) & 0xFF)
        if len(out) >= length:
            break
        out.append((cur_acc >> 24) & 0xFF)

        counter += 1

    return bytes(out[:length])


def decrypt(encrypted_b64, seed, media_id):
    b64 = encrypted_b64.replace("-", "+").replace("_", "/")
    pad = 4 - (len(b64) % 4)
    if pad != 4:
        b64 += "=" * pad
    data = base64.b64decode(b64)

    mixer, acc = build_mixer(seed, media_id)

    print(f"Mixer slots set: {sum(1 for v in mixer if v is not None)}")
    print(f"Acc: {acc}")

    keystream = generate_keystream(mixer, acc, len(data))
    decrypted = bytes(a ^ b for a, b in zip(data, keystream))

    for i, m in enumerate(MAGIC):
        if decrypted[i] != m:
            print(f"MAGIC BYTE {i}: expected {m}, got {decrypted[i]}")
            print(f"First 32 decrypted: {list(decrypted[:32])}")
            print(f"First 32 keystream: {list(keystream[:32])}")
            print(f"First 32 data:      {list(data[:32])}")
            raise ValueError(f"Decrypt failed at magic byte {i}")

    return decrypted[len(MAGIC) :].decode("utf-8")


if __name__ == "__main__":
    encrypted = (
        "7JJtXJem19ajoBINXjaF-jPquMGwMNvIT_2rwTzxzMM9EUzKlbpBWcTJIN_nCLXj2njyISMsr2N-"
        "osSr4Wy45ISQwLKzixpuo37ujMQFsqxKP-jYM_Gi3ZUR1W3sx1XYzcrwD2cHabe6DrwL1Cp2WEd8J"
        "tMmWtg1Bb_pbo4mV-kCQt5lVVHnsmhRQgv2TWYqHDq4uGxNMTf5RRy199e54SaT_wtqNCZEhilgBK"
        "N8W7qV0J3x_7UKUhcreKmHqoTSaYqvL54GrEU-WAcMtkn2nRNZeDoNdI43cgGZ4V4M3EjzvZjpjsA"
        "3HxZ1E0EHVuNBDy_ncSHaCOnB7PzFrfU3jjxNPZ-HpabnY45AH1mupaScS5lHdD8mzpt2NYmlmFoV"
        "8gpSwFbA678XrIa7xz3rnDVWiKxWO23mI1hBfAdPkD7FyoxiefPx2jlcuExTxiUwizBcFg6AxmBqX"
        "HZw-zqnhE_o3un-shscsFEFeboZ0Z1Q5c8fU9Oe9c3GS4JThS39bN2b5aRFnRa3umWDODaLyKEn175"
        "s4fd2lbKnRpIAG_LLNlyz05087oDWMuIKVZ2f4PFa9LtwDHVx070IJjzcmRxHyqYjB2h_vNyEo2OG"
        "eBXvBScAKbgnG4NxV7Z4Uo3VLUtIoJ8ZxM7VMyHwqHUfMz9Ud8xotOxUNKFSaZBUl11ZoYYWbgTnn"
        "MliklqcNiE2uCXqnsGXvMwAjJgKpo2lG0RpMGjao7yraIXIdJPbp34sVYL_-ZTIqMDNjrlWx60SGj"
        "HOv5yvPPBj41G0h6qeFY5_GRfD8gsSPGdgYFkPouw4GeenhV_i8Tdx"
    )
    seed = "59513903.dUA10xDdJ2yNhJtsgBZ2su"
    media_id = "111819"

    result = decrypt(encrypted, seed, media_id)
    print("SUCCESS! Decrypted JSON:")
    parsed = json.loads(result)
    print(json.dumps(parsed, indent=2))
