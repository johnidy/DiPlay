/*
 * Standalone RFC 8439 ChaCha20-Poly1305 AEAD JNI accelerator for DiPlay TV (Android 4.4 / Dalvik).
 *
 * Android 4.4 has no platform ChaCha20-Poly1305 Cipher, so AirPlay video/audio decryption would
 * otherwise fall back to pure-Java BouncyCastle on Dalvik (~0.5 MB/s, 40-168 ms per video frame).
 * This native implementation provides constant-time tag verification and ~200x faster throughput
 * with zero C++ or post-API-19 libc dependencies.
 */
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#ifndef DIPLAY_CHACHA_HOST_TEST
#include <jni.h>
#define JNI_EXPORT __attribute__((visibility("default")))
#endif

static inline uint32_t load32_le(const uint8_t *p) {
    return ((uint32_t)p[0]) |
           ((uint32_t)p[1] << 8) |
           ((uint32_t)p[2] << 16) |
           ((uint32_t)p[3] << 24);
}

static inline void store32_le(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xffu);
    p[1] = (uint8_t)((v >> 8) & 0xffu);
    p[2] = (uint8_t)((v >> 16) & 0xffu);
    p[3] = (uint8_t)((v >> 24) & 0xffu);
}

static inline void store64_le(uint8_t *p, uint64_t v) {
    store32_le(p, (uint32_t)(v & 0xffffffffu));
    store32_le(p + 4, (uint32_t)(v >> 32));
}

static inline uint32_t rotl32(uint32_t v, int n) {
    return (v << n) | (v >> (32 - n));
}

#define QUARTERROUND(a, b, c, d) \
    do {                         \
        a += b; d ^= a; d = rotl32(d, 16); \
        c += d; b ^= c; b = rotl32(b, 12); \
        a += b; d ^= a; d = rotl32(d, 8);  \
        c += d; b ^= c; b = rotl32(b, 7);  \
    } while (0)

static void chacha20_block(const uint32_t state[16], uint8_t out[64]) {
    uint32_t x0 = state[0],  x1 = state[1],  x2 = state[2],  x3 = state[3];
    uint32_t x4 = state[4],  x5 = state[5],  x6 = state[6],  x7 = state[7];
    uint32_t x8 = state[8],  x9 = state[9],  x10 = state[10], x11 = state[11];
    uint32_t x12 = state[12], x13 = state[13], x14 = state[14], x15 = state[15];

    for (int i = 0; i < 10; i++) {
        QUARTERROUND(x0, x4, x8, x12);
        QUARTERROUND(x1, x5, x9, x13);
        QUARTERROUND(x2, x6, x10, x14);
        QUARTERROUND(x3, x7, x11, x15);
        QUARTERROUND(x0, x5, x10, x15);
        QUARTERROUND(x1, x6, x11, x12);
        QUARTERROUND(x2, x7, x8, x13);
        QUARTERROUND(x3, x4, x9, x14);
    }

    store32_le(out + 0,  x0 + state[0]);
    store32_le(out + 4,  x1 + state[1]);
    store32_le(out + 8,  x2 + state[2]);
    store32_le(out + 12, x3 + state[3]);
    store32_le(out + 16, x4 + state[4]);
    store32_le(out + 20, x5 + state[5]);
    store32_le(out + 24, x6 + state[6]);
    store32_le(out + 28, x7 + state[7]);
    store32_le(out + 32, x8 + state[8]);
    store32_le(out + 36, x9 + state[9]);
    store32_le(out + 40, x10 + state[10]);
    store32_le(out + 44, x11 + state[11]);
    store32_le(out + 48, x12 + state[12]);
    store32_le(out + 52, x13 + state[13]);
    store32_le(out + 56, x14 + state[14]);
    store32_le(out + 60, x15 + state[15]);
}

static void chacha20_init_state(uint32_t state[16], const uint8_t key[32], uint32_t counter, const uint8_t nonce[12]) {
    state[0] = 0x61707865u;
    state[1] = 0x3320646eu;
    state[2] = 0x79622d32u;
    state[3] = 0x6b206574u;
    for (int i = 0; i < 8; i++) {
        state[4 + i] = load32_le(key + i * 4);
    }
    state[12] = counter;
    state[13] = load32_le(nonce + 0);
    state[14] = load32_le(nonce + 4);
    state[15] = load32_le(nonce + 8);
}

static void chacha20_xor(
    const uint8_t key[32],
    uint32_t initial_counter,
    const uint8_t nonce[12],
    const uint8_t *in,
    uint8_t *out,
    size_t len
) {
    uint32_t state[16];
    uint8_t block[64];
    chacha20_init_state(state, key, initial_counter, nonce);

    size_t offset = 0;
    while (offset + 64 <= len) {
        chacha20_block(state, block);
        state[12]++;
        for (size_t i = 0; i < 64; i += 4) {
            uint32_t a = load32_le(in + offset + i);
            uint32_t b = load32_le(block + i);
            store32_le(out + offset + i, a ^ b);
        }
        offset += 64;
    }
    if (offset < len) {
        chacha20_block(state, block);
        size_t rem = len - offset;
        for (size_t i = 0; i < rem; i++) {
            out[offset + i] = in[offset + i] ^ block[i];
        }
    }
    memset(block, 0, sizeof(block));
    memset(state, 0, sizeof(state));
}

/* Poly1305 (26-bit limbs, Donna-32 algorithm) */
typedef struct {
    uint32_t r[5];
    uint32_t h[5];
    uint32_t pad[4];
    uint8_t buffer[16];
    size_t leftover;
} poly1305_ctx;

static void poly1305_init(poly1305_ctx *st, const uint8_t key[32]) {
    st->r[0] = (load32_le(key + 0)) & 0x3ffffffu;
    st->r[1] = (load32_le(key + 3) >> 2) & 0x3ffff03u;
    st->r[2] = (load32_le(key + 6) >> 4) & 0x3ffc0ffu;
    st->r[3] = (load32_le(key + 9) >> 6) & 0x3f03fffu;
    st->r[4] = (load32_le(key + 12) >> 8) & 0x00fffffu;

    st->h[0] = 0;
    st->h[1] = 0;
    st->h[2] = 0;
    st->h[3] = 0;
    st->h[4] = 0;

    st->pad[0] = load32_le(key + 16);
    st->pad[1] = load32_le(key + 20);
    st->pad[2] = load32_le(key + 24);
    st->pad[3] = load32_le(key + 28);

    st->leftover = 0;
}

static void poly1305_blocks(poly1305_ctx *st, const uint8_t *m, size_t bytes, int is_final) {
    const uint32_t hibit = is_final ? 0u : (1u << 24);
    const uint32_t r0 = st->r[0];
    const uint32_t r1 = st->r[1];
    const uint32_t r2 = st->r[2];
    const uint32_t r3 = st->r[3];
    const uint32_t r4 = st->r[4];

    const uint32_t s1 = r1 * 5u;
    const uint32_t s2 = r2 * 5u;
    const uint32_t s3 = r3 * 5u;
    const uint32_t s4 = r4 * 5u;

    uint32_t h0 = st->h[0];
    uint32_t h1 = st->h[1];
    uint32_t h2 = st->h[2];
    uint32_t h3 = st->h[3];
    uint32_t h4 = st->h[4];

    while (bytes >= 16) {
        h0 += (load32_le(m + 0)) & 0x3ffffffu;
        h1 += (load32_le(m + 3) >> 2) & 0x3ffffffu;
        h2 += (load32_le(m + 6) >> 4) & 0x3ffffffu;
        h3 += (load32_le(m + 9) >> 6) & 0x3ffffffu;
        h4 += (load32_le(m + 12) >> 8) | hibit;

        uint64_t d0 = (uint64_t)h0 * r0 + (uint64_t)h1 * s4 + (uint64_t)h2 * s3 + (uint64_t)h3 * s2 + (uint64_t)h4 * s1;
        uint64_t d1 = (uint64_t)h0 * r1 + (uint64_t)h1 * r0 + (uint64_t)h2 * s4 + (uint64_t)h3 * s3 + (uint64_t)h4 * s2;
        uint64_t d2 = (uint64_t)h0 * r2 + (uint64_t)h1 * r1 + (uint64_t)h2 * r0 + (uint64_t)h3 * s4 + (uint64_t)h4 * s3;
        uint64_t d3 = (uint64_t)h0 * r3 + (uint64_t)h1 * r2 + (uint64_t)h2 * r1 + (uint64_t)h3 * r0 + (uint64_t)h4 * s4;
        uint64_t d4 = (uint64_t)h0 * r4 + (uint64_t)h1 * r3 + (uint64_t)h2 * r2 + (uint64_t)h3 * r1 + (uint64_t)h4 * r0;

        uint32_t c;
        c = (uint32_t)(d0 >> 26); h0 = (uint32_t)d0 & 0x3ffffffu;
        d1 += c; c = (uint32_t)(d1 >> 26); h1 = (uint32_t)d1 & 0x3ffffffu;
        d2 += c; c = (uint32_t)(d2 >> 26); h2 = (uint32_t)d2 & 0x3ffffffu;
        d3 += c; c = (uint32_t)(d3 >> 26); h3 = (uint32_t)d3 & 0x3ffffffu;
        d4 += c; c = (uint32_t)(d4 >> 26); h4 = (uint32_t)d4 & 0x3ffffffu;
        h0 += c * 5u; c = h0 >> 26; h0 &= 0x3ffffffu;
        h1 += c;

        m += 16;
        bytes -= 16;
    }

    st->h[0] = h0;
    st->h[1] = h1;
    st->h[2] = h2;
    st->h[3] = h3;
    st->h[4] = h4;
}

static void poly1305_update(poly1305_ctx *st, const uint8_t *m, size_t bytes) {
    if (st->leftover > 0) {
        size_t want = 16 - st->leftover;
        if (want > bytes) want = bytes;
        memcpy(st->buffer + st->leftover, m, want);
        bytes -= want;
        m += want;
        st->leftover += want;
        if (st->leftover < 16) return;
        poly1305_blocks(st, st->buffer, 16, 0);
        st->leftover = 0;
    }

    if (bytes >= 16) {
        size_t want = bytes & ~(size_t)15;
        poly1305_blocks(st, m, want, 0);
        m += want;
        bytes -= want;
    }

    if (bytes > 0) {
        memcpy(st->buffer, m, bytes);
        st->leftover = bytes;
    }
}

static void poly1305_finish(poly1305_ctx *st, uint8_t mac[16]) {
    if (st->leftover > 0) {
        size_t i = st->leftover;
        st->buffer[i++] = 1;
        while (i < 16) st->buffer[i++] = 0;
        poly1305_blocks(st, st->buffer, 16, 1);
    }

    uint32_t h0 = st->h[0];
    uint32_t h1 = st->h[1];
    uint32_t h2 = st->h[2];
    uint32_t h3 = st->h[3];
    uint32_t h4 = st->h[4];

    uint32_t c;
    c = h1 >> 26; h1 &= 0x3ffffffu;
    h2 += c; c = h2 >> 26; h2 &= 0x3ffffffu;
    h3 += c; c = h3 >> 26; h3 &= 0x3ffffffu;
    h4 += c; c = h4 >> 26; h4 &= 0x3ffffffu;
    h0 += c * 5u; c = h0 >> 26; h0 &= 0x3ffffffu;
    h1 += c;

    uint32_t g0 = h0 + 5u; c = g0 >> 26; g0 &= 0x3ffffffu;
    uint32_t g1 = h1 + c;  c = g1 >> 26; g1 &= 0x3ffffffu;
    uint32_t g2 = h2 + c;  c = g2 >> 26; g2 &= 0x3ffffffu;
    uint32_t g3 = h3 + c;  c = g3 >> 26; g3 &= 0x3ffffffu;
    uint32_t g4 = h4 + c - (1u << 26);

    uint32_t mask = (g4 >> 31) - 1u;
    g0 &= mask; g1 &= mask; g2 &= mask; g3 &= mask; g4 &= mask;
    mask = ~mask;
    h0 = (h0 & mask) | g0;
    h1 = (h1 & mask) | g1;
    h2 = (h2 & mask) | g2;
    h3 = (h3 & mask) | g3;
    h4 = (h4 & mask) | g4;

    h0 = ((h0)       | (h1 << 26)) & 0xffffffffu;
    h1 = ((h1 >> 6)  | (h2 << 20)) & 0xffffffffu;
    h2 = ((h2 >> 12) | (h3 << 14)) & 0xffffffffu;
    h3 = ((h3 >> 18) | (h4 << 8))  & 0xffffffffu;

    uint64_t f;
    f = (uint64_t)h0 + st->pad[0];                h0 = (uint32_t)f;
    f = (uint64_t)h1 + st->pad[1] + (f >> 32);    h1 = (uint32_t)f;
    f = (uint64_t)h2 + st->pad[2] + (f >> 32);    h2 = (uint32_t)f;
    f = (uint64_t)h3 + st->pad[3] + (f >> 32);    h3 = (uint32_t)f;

    store32_le(mac + 0, h0);
    store32_le(mac + 4, h1);
    store32_le(mac + 8, h2);
    store32_le(mac + 12, h3);

    memset(st, 0, sizeof(*st));
}

static void aead_compute_tag(
    const uint8_t key[32],
    const uint8_t nonce[12],
    const uint8_t *aad,
    size_t aad_len,
    const uint8_t *ct,
    size_t ct_len,
    uint8_t tag_out[16]
) {
    static const uint8_t zeros[16] = {0};
    uint32_t state[16];
    uint8_t otk_block[64];
    chacha20_init_state(state, key, 0u, nonce);
    chacha20_block(state, otk_block);

    poly1305_ctx poly;
    poly1305_init(&poly, otk_block);
    if (aad_len > 0) {
        poly1305_update(&poly, aad, aad_len);
        size_t aad_pad = (16u - (aad_len & 15u)) & 15u;
        if (aad_pad > 0) poly1305_update(&poly, zeros, aad_pad);
    }
    if (ct_len > 0) {
        poly1305_update(&poly, ct, ct_len);
        size_t ct_pad = (16u - (ct_len & 15u)) & 15u;
        if (ct_pad > 0) poly1305_update(&poly, zeros, ct_pad);
    }
    uint8_t lengths[16];
    store64_le(lengths + 0, (uint64_t)aad_len);
    store64_le(lengths + 8, (uint64_t)ct_len);
    poly1305_update(&poly, lengths, 16);
    poly1305_finish(&poly, tag_out);

    memset(otk_block, 0, sizeof(otk_block));
    memset(state, 0, sizeof(state));
}

static void aead_chacha20_poly1305_seal(
    const uint8_t key[32],
    const uint8_t nonce[12],
    const uint8_t *plaintext,
    size_t pt_len,
    const uint8_t *aad,
    size_t aad_len,
    uint8_t *out_ct_and_tag
) {
    if (pt_len > 0) {
        chacha20_xor(key, 1u, nonce, plaintext, out_ct_and_tag, pt_len);
    }
    aead_compute_tag(key, nonce, aad, aad_len, out_ct_and_tag, pt_len, out_ct_and_tag + pt_len);
}

static int aead_chacha20_poly1305_open(
    const uint8_t key[32],
    const uint8_t nonce[12],
    const uint8_t *ct_and_tag,
    size_t ct_and_tag_len,
    const uint8_t *aad,
    size_t aad_len,
    uint8_t *out_plaintext
) {
    if (ct_and_tag_len < 16) return 0;
    size_t ct_len = ct_and_tag_len - 16;
    uint8_t expected_tag[16];
    aead_compute_tag(key, nonce, aad, aad_len, ct_and_tag, ct_len, expected_tag);

    const uint8_t *actual_tag = ct_and_tag + ct_len;
    uint32_t diff = 0;
    for (int i = 0; i < 16; i++) {
        diff |= (uint32_t)(expected_tag[i] ^ actual_tag[i]);
    }
    memset(expected_tag, 0, sizeof(expected_tag));
    if (diff != 0) return 0;

    if (ct_len > 0) {
        chacha20_xor(key, 1u, nonce, ct_and_tag, out_plaintext, ct_len);
    }
    return 1;
}

#ifndef DIPLAY_CHACHA_HOST_TEST

#define STACK_BUF_LIMIT 4096

static void throw_class(JNIEnv *env, const char *class_name, const char *message) {
    jclass cls = (*env)->FindClass(env, class_name);
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, message);
        (*env)->DeleteLocalRef(env, cls);
    }
}

JNI_EXPORT jbyteArray JNICALL
Java_com_shihab_diplay_tv_NativeChacha_nativeSeal(
    JNIEnv *env,
    jclass clazz,
    jbyteArray jkey,
    jbyteArray jnonce,
    jbyteArray jplaintext,
    jbyteArray jaad
) {
    (void)clazz;
    if (jkey == NULL || jnonce == NULL || jplaintext == NULL || jaad == NULL) {
        throw_class(env, "java/lang/IllegalArgumentException", "null ChaCha20-Poly1305 argument");
        return NULL;
    }
    jsize key_len = (*env)->GetArrayLength(env, jkey);
    jsize nonce_len = (*env)->GetArrayLength(env, jnonce);
    jsize pt_len = (*env)->GetArrayLength(env, jplaintext);
    jsize aad_len = (*env)->GetArrayLength(env, jaad);
    if (key_len != 32 || nonce_len != 12 || pt_len < 0 || aad_len < 0) {
        throw_class(env, "java/lang/IllegalArgumentException", "invalid ChaCha20-Poly1305 parameter size");
        return NULL;
    }

    uint8_t key[32];
    uint8_t nonce[12];
    (*env)->GetByteArrayRegion(env, jkey, 0, 32, (jbyte *)key);
    (*env)->GetByteArrayRegion(env, jnonce, 0, 12, (jbyte *)nonce);

    jbyte *pt_ptr = pt_len > 0 ? (*env)->GetByteArrayElements(env, jplaintext, NULL) : NULL;
    jbyte *aad_ptr = aad_len > 0 ? (*env)->GetByteArrayElements(env, jaad, NULL) : NULL;
    if ((pt_len > 0 && pt_ptr == NULL) || (aad_len > 0 && aad_ptr == NULL)) {
        if (pt_ptr != NULL) (*env)->ReleaseByteArrayElements(env, jplaintext, pt_ptr, JNI_ABORT);
        if (aad_ptr != NULL) (*env)->ReleaseByteArrayElements(env, jaad, aad_ptr, JNI_ABORT);
        return NULL;
    }

    size_t out_len = (size_t)pt_len + 16u;
    uint8_t stack_out[STACK_BUF_LIMIT];
    uint8_t *out_buf = out_len <= STACK_BUF_LIMIT ? stack_out : (uint8_t *)malloc(out_len);
    jbyteArray result = NULL;
    if (out_buf == NULL) {
        throw_class(env, "java/lang/OutOfMemoryError", "native ChaCha20 seal allocation failed");
    } else {
        aead_chacha20_poly1305_seal(
            key, nonce,
            (const uint8_t *)pt_ptr, (size_t)pt_len,
            (const uint8_t *)aad_ptr, (size_t)aad_len,
            out_buf
        );
        result = (*env)->NewByteArray(env, (jsize)out_len);
        if (result != NULL) {
            (*env)->SetByteArrayRegion(env, result, 0, (jsize)out_len, (const jbyte *)out_buf);
        }
        if (out_buf != stack_out) free(out_buf);
    }

    if (pt_ptr != NULL) (*env)->ReleaseByteArrayElements(env, jplaintext, pt_ptr, JNI_ABORT);
    if (aad_ptr != NULL) (*env)->ReleaseByteArrayElements(env, jaad, aad_ptr, JNI_ABORT);
    memset(key, 0, sizeof(key));
    return result;
}

JNI_EXPORT jbyteArray JNICALL
Java_com_shihab_diplay_tv_NativeChacha_nativeOpen(
    JNIEnv *env,
    jclass clazz,
    jbyteArray jkey,
    jbyteArray jnonce,
    jbyteArray jct_and_tag,
    jbyteArray jaad
) {
    (void)clazz;
    if (jkey == NULL || jnonce == NULL || jct_and_tag == NULL || jaad == NULL) {
        throw_class(env, "java/lang/IllegalArgumentException", "null ChaCha20-Poly1305 argument");
        return NULL;
    }
    jsize key_len = (*env)->GetArrayLength(env, jkey);
    jsize nonce_len = (*env)->GetArrayLength(env, jnonce);
    jsize ct_and_tag_len = (*env)->GetArrayLength(env, jct_and_tag);
    jsize aad_len = (*env)->GetArrayLength(env, jaad);
    if (key_len != 32 || nonce_len != 12 || aad_len < 0) {
        throw_class(env, "java/lang/IllegalArgumentException", "invalid ChaCha20-Poly1305 parameter size");
        return NULL;
    }
    if (ct_and_tag_len < 16) {
        throw_class(env, "javax/crypto/AEADBadTagException", "ciphertext shorter than Poly1305 tag");
        return NULL;
    }

    uint8_t key[32];
    uint8_t nonce[12];
    (*env)->GetByteArrayRegion(env, jkey, 0, 32, (jbyte *)key);
    (*env)->GetByteArrayRegion(env, jnonce, 0, 12, (jbyte *)nonce);

    jbyte *ct_ptr = (*env)->GetByteArrayElements(env, jct_and_tag, NULL);
    jbyte *aad_ptr = aad_len > 0 ? (*env)->GetByteArrayElements(env, jaad, NULL) : NULL;
    if (ct_ptr == NULL || (aad_len > 0 && aad_ptr == NULL)) {
        if (ct_ptr != NULL) (*env)->ReleaseByteArrayElements(env, jct_and_tag, ct_ptr, JNI_ABORT);
        if (aad_ptr != NULL) (*env)->ReleaseByteArrayElements(env, jaad, aad_ptr, JNI_ABORT);
        return NULL;
    }

    size_t pt_len = (size_t)ct_and_tag_len - 16u;
    uint8_t stack_out[STACK_BUF_LIMIT];
    uint8_t *out_buf = pt_len == 0 ? stack_out : (pt_len <= STACK_BUF_LIMIT ? stack_out : (uint8_t *)malloc(pt_len));
    jbyteArray result = NULL;
    int ok = 0;
    if (out_buf == NULL) {
        throw_class(env, "java/lang/OutOfMemoryError", "native ChaCha20 open allocation failed");
    } else {
        ok = aead_chacha20_poly1305_open(
            key, nonce,
            (const uint8_t *)ct_ptr, (size_t)ct_and_tag_len,
            (const uint8_t *)aad_ptr, (size_t)aad_len,
            out_buf
        );
        if (ok) {
            result = (*env)->NewByteArray(env, (jsize)pt_len);
            if (result != NULL && pt_len > 0) {
                (*env)->SetByteArrayRegion(env, result, 0, (jsize)pt_len, (const jbyte *)out_buf);
            }
        }
        if (out_buf != stack_out) free(out_buf);
    }

    (*env)->ReleaseByteArrayElements(env, jct_and_tag, ct_ptr, JNI_ABORT);
    if (aad_ptr != NULL) (*env)->ReleaseByteArrayElements(env, jaad, aad_ptr, JNI_ABORT);
    memset(key, 0, sizeof(key));

    if (!ok && !(*env)->ExceptionCheck(env)) {
        throw_class(env, "javax/crypto/AEADBadTagException", "ChaCha20-Poly1305 tag verification failed");
    }
    return result;
}

#endif
