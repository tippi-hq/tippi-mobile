// Lets Kotlin call libsodium. It only checks lengths and copies: everything else is Kotlin's or
// libsodium's. Functions return null when an input has the wrong length or libsodium refuses it.

#include <jni.h>
#include <sodium.h>

#define SODIUM(type, name) JNIEXPORT type JNICALL Java_dev_tippi_mobile_link_Sodium_##name
#define KEM_PUBLIC crypto_kem_xwing_PUBLICKEYBYTES
#define KEM_SECRET crypto_kem_xwing_SECRETKEYBYTES
#define KEM_CIPHERTEXT crypto_kem_xwing_CIPHERTEXTBYTES
#define KEM_SHARED crypto_kem_xwing_SHAREDSECRETBYTES
#define SIGN_PUBLIC crypto_sign_PUBLICKEYBYTES
#define SIGN_SECRET crypto_sign_SECRETKEYBYTES
#define POINT crypto_core_ristretto255_BYTES

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm;
    (void) reserved;
    // Failing here stops the library from loading, so nothing can run without a source of randomness.
    return sodium_init() < 0 ? JNI_ERR : JNI_VERSION_1_6;
}

static int take(JNIEnv *env, jbyteArray from, unsigned char *to, jsize length) {
    if (from == NULL || (*env)->GetArrayLength(env, from) != length) return 0;
    (*env)->GetByteArrayRegion(env, from, 0, length, (jbyte *) to);
    return 1;
}

static jbyteArray give(JNIEnv *env, const unsigned char *from, jsize length) {
    jbyteArray array = (*env)->NewByteArray(env, length);
    if (array != NULL) (*env)->SetByteArrayRegion(env, array, 0, length, (const jbyte *) from);
    return array;
}

// The public key, then the secret key.
SODIUM(jbyteArray, signKeyPair)(JNIEnv *env, jobject self, jbyteArray seed_) {
    (void) self;
    unsigned char seed[crypto_sign_SEEDBYTES], keys[SIGN_PUBLIC + SIGN_SECRET];
    jbyteArray result = NULL;
    if (take(env, seed_, seed, sizeof seed) &&
        crypto_sign_seed_keypair(keys, keys + SIGN_PUBLIC, seed) == 0) {
        result = give(env, keys, sizeof keys);
    }
    sodium_memzero(seed, sizeof seed);
    sodium_memzero(keys, sizeof keys);
    return result;
}

SODIUM(jbyteArray, sign)(JNIEnv *env, jobject self, jbyteArray message_, jbyteArray key_) {
    (void) self;
    unsigned char key[SIGN_SECRET], signature[crypto_sign_BYTES];
    jbyteArray result = NULL;
    jbyte *message = (*env)->GetByteArrayElements(env, message_, NULL);
    if (message == NULL) return NULL;
    if (take(env, key_, key, sizeof key) &&
        crypto_sign_detached(signature, NULL, (const unsigned char *) message,
                             (unsigned long long) (*env)->GetArrayLength(env, message_), key) == 0) {
        result = give(env, signature, sizeof signature);
    }
    (*env)->ReleaseByteArrayElements(env, message_, message, JNI_ABORT);
    sodium_memzero(key, sizeof key);
    return result;
}

SODIUM(jboolean, isSignature)(JNIEnv *env, jobject self, jbyteArray signature_, jbyteArray message_,
                              jbyteArray key_) {
    (void) self;
    unsigned char key[SIGN_PUBLIC], signature[crypto_sign_BYTES];
    if (!take(env, key_, key, sizeof key) || !take(env, signature_, signature, sizeof signature)) {
        return JNI_FALSE;
    }
    jbyte *message = (*env)->GetByteArrayElements(env, message_, NULL);
    if (message == NULL) return JNI_FALSE;
    int result = crypto_sign_verify_detached(
        signature, (const unsigned char *) message,
        (unsigned long long) (*env)->GetArrayLength(env, message_), key);
    (*env)->ReleaseByteArrayElements(env, message_, message, JNI_ABORT);
    return result == 0 ? JNI_TRUE : JNI_FALSE;
}

// The public key, then the secret key.
SODIUM(jbyteArray, kemKeyPair)(JNIEnv *env, jobject self, jbyteArray seed_) {
    (void) self;
    unsigned char seed[crypto_kem_xwing_SEEDBYTES], keys[KEM_PUBLIC + KEM_SECRET];
    jbyteArray result = NULL;
    if (take(env, seed_, seed, sizeof seed) &&
        crypto_kem_xwing_seed_keypair(keys, keys + KEM_PUBLIC, seed) == 0) {
        result = give(env, keys, sizeof keys);
    }
    sodium_memzero(seed, sizeof seed);
    sodium_memzero(keys, sizeof keys);
    return result;
}

// The ciphertext, then the secret.
SODIUM(jbyteArray, encapsulate)(JNIEnv *env, jobject self, jbyteArray key_, jbyteArray seed_) {
    (void) self;
    unsigned char key[KEM_PUBLIC], seed[64], output[KEM_CIPHERTEXT + KEM_SHARED];
    jbyteArray result = NULL;
    if (take(env, key_, key, sizeof key) && take(env, seed_, seed, sizeof seed) &&
        crypto_kem_xwing_enc_deterministic(output, output + KEM_CIPHERTEXT, key, seed) == 0) {
        result = give(env, output, sizeof output);
    }
    sodium_memzero(seed, sizeof seed);
    sodium_memzero(output, sizeof output);
    return result;
}

SODIUM(jbyteArray, decapsulate)(JNIEnv *env, jobject self, jbyteArray ciphertext_, jbyteArray key_) {
    (void) self;
    unsigned char ciphertext[KEM_CIPHERTEXT], key[KEM_SECRET], secret[KEM_SHARED];
    jbyteArray result = NULL;
    if (take(env, ciphertext_, ciphertext, sizeof ciphertext) && take(env, key_, key, sizeof key) &&
        crypto_kem_xwing_dec(secret, ciphertext, key) == 0) {
        result = give(env, secret, sizeof secret);
    }
    sodium_memzero(key, sizeof key);
    sodium_memzero(secret, sizeof secret);
    return result;
}

SODIUM(jbyteArray, pointFromHash)(JNIEnv *env, jobject self, jbyteArray hash_) {
    (void) self;
    unsigned char hash[crypto_core_ristretto255_HASHBYTES], point[POINT];
    jbyteArray result = NULL;
    if (take(env, hash_, hash, sizeof hash) && crypto_core_ristretto255_from_hash(point, hash) == 0) {
        result = give(env, point, sizeof point);
    }
    sodium_memzero(hash, sizeof hash);
    sodium_memzero(point, sizeof point);
    return result;
}

// Null too if the result is the neutral element.
SODIUM(jbyteArray, multiply)(JNIEnv *env, jobject self, jbyteArray point_, jbyteArray scalar_) {
    (void) self;
    unsigned char point[POINT], scalar[crypto_core_ristretto255_SCALARBYTES], product[POINT];
    jbyteArray result = NULL;
    if (take(env, point_, point, sizeof point) && take(env, scalar_, scalar, sizeof scalar) &&
        crypto_scalarmult_ristretto255(product, scalar, point) == 0) {
        result = give(env, product, sizeof product);
    }
    sodium_memzero(scalar, sizeof scalar);
    sodium_memzero(product, sizeof product);
    return result;
}
