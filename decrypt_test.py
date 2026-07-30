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


def toSigned(x):
    return x if x < 0x80000000 else x - 0x100000000


def splitmix32(x, tag=""):
    orig = x & 0xFFFFFFFF
    v = mask32(x)
    v = v ^ (v >> 16)
    s1 = v
    v = mask32(v * 2246822507)
    s2 = v
    v = v ^ (v >> 13)
    s3 = v
    v = mask32(v * 3266489909)
    s4 = v
    v = v ^ (v >> 16)
    s5 = v
    if tag:
        # Print Kotlin-signed representation for comparison
        print(
            f"SM32[{tag}] in={toSigned(orig)}  s1={toSigned(s1)}  s2={toSigned(s2)}  s3={toSigned(s3)}  s4={toSigned(s4)}  s5={toSigned(s5)}  out={toSigned(v)}"
        )
    return v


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
    h_pre = h
    out = splitmix32(h, "fnv1a")
    print(f"FNV1A seed={s}  h_pre={toSigned(h_pre)}  out={toSigned(out)}")
    return out


def build_mixer(seed, media_id):
    fnh = fnv1a(seed)
    smId = splitmix32(mask32(int(media_id) ^ GOLDEN), "smId")
    a0 = splitmix32(fnh ^ smId, "a0")
    print(f"BMIX fnv1a={toSigned(fnh)}  smId={toSigned(smId)}  a0={toSigned(a0)}")

    s = [None] * 61
    a = a0
    for e in range(8):
        t = a % 61
        a_before = a
        a_rotl = rotl(mask32(a + GOLDEN), 7 + (7 & e))
        a = a_rotl
        slot_val = mask32(a ^ splitmix32(a, f"s[{e}]"))
        s[t] = slot_val
        a = splitmix32(mask32(a + t), f"a_next[{e}]")
        print(
            f"BMIX[{e}] t={t}  a_before={toSigned(a_before)}  a_afterRotl={toSigned(a_rotl)}  slotVal={toSigned(slot_val)}  a_next={toSigned(a)}"
        )

    acc = splitmix32(mask32(2779096485 ^ a), "acc")
    slot_set = {i for i, v in enumerate(s) if v is not None}
    print(f"BMIX acc={toSigned(acc)}  setSlots={sorted(slot_set)}")
    return s, acc


def generate_keystream(mixer, acc, length):
    slot_set = {i for i, v in enumerate(mixer) if v is not None}
    state = mixer[:]
    cur_acc = acc
    out = bytearray()
    counter = 0

    while len(out) < length:
        n = cur_acc % 61
        exists = n in slot_set
        i = -1 if exists else 0
        l_val = state[n] if state[n] is not None else 0

        mix = mask32(GOLDEN * (counter + 1))
        a_val = mask32(l_val ^ mix)
        d = mask32(mask32(cur_acc ^ a_val) | mask32(cur_acc & a_val & i))
        d = mask32(
            rotl(mask32(d + cur_acc), 31 & n) ^ rotl(cur_acc, 31 & mask32(n * 7))
        )
        d_before = d
        cur_acc = splitmix32(mask32(d + GOLDEN), f"ks[{counter}]")

        state[n] = cur_acc
        slot_set.add(n)

        if counter < 3:
            print(
                f"KS[{counter}] n={n} exists={exists} lVal={toSigned(l_val)} mix={toSigned(mix)} aVal={toSigned(a_val)} d={toSigned(d_before)} curAcc={toSigned(cur_acc)}"
            )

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

    first16 = " ".join(f"{b:02X}" for b in out[:16])
    print(f"KS first16: {first16}")
    return bytes(out[:length])


def decrypt(encrypted_b64, seed, media_id):
    b64 = encrypted_b64.replace("-", "+").replace("_", "/")
    pad = 4 - (len(b64) % 4)
    if pad != 4:
        b64 += "=" * pad
    data = base64.b64decode(b64)

    mixer, acc = build_mixer(seed, media_id)

    print(f"Mixer slots set: {sum(1 for v in mixer if v is not None)}")
    print(f"Acc: {toSigned(acc)}")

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

    result = decrypt(encrypted, seed, int(media_id))
    print("SUCCESS! Decrypted JSON:")
    parsed = json.loads(result)
    print(json.dumps(parsed, indent=2))
