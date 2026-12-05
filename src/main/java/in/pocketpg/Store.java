package in.pocketpg;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Settings live in SharedPreferences. Secrets are wrapped with an AES-GCM key
 * held in the Android keystore, so the plaintext never sits on disk. Backups
 * are switched off in the manifest, so neither file is exported by Android.
 *
 * A keystore key does not survive an uninstall, which is why the backup
 * recovery key is shown to the owner and stored by them, not only here.
 */
final class Store {
    private static final String PREFS = "pocketpg";
    private static final String KEY_ALIAS = "pocketpg-master";
    private final SharedPreferences prefs;
    /**
     * Decrypted secrets, so the keystore is asked once per secret per process.
     *
     * Without this, every authenticated request decrypted the owner token
     * again. The keystore caps concurrent operations, so a burst of requests
     * made some decryptions fail — and a failed decryption looked exactly like
     * a missing secret, which used to mint a replacement and lock every client
     * out. The cache removes the pressure; the engine no longer replaces a
     * secret that exists but could not be read.
     */
    private final java.util.Map<String, String> secrets = new java.util.HashMap<>();
    /** The keystore is not happy with concurrent cipher operations; serialise them. */
    private static final Object KEYSTORE = new Object();

    Store(Context ctx) {
        prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    String get(String k, String def) { return prefs.getString(k, def); }

    void put(String k, String v) { prefs.edit().putString(k, v).apply(); }

    boolean getBool(String k, boolean def) { return prefs.getBoolean(k, def); }

    void putBool(String k, boolean v) { prefs.edit().putBoolean(k, v).apply(); }

    int getInt(String k, int def) { return prefs.getInt(k, def); }

    void putInt(String k, int v) { prefs.edit().putInt(k, v).apply(); }

    boolean has(String k) { return prefs.contains(k); }

    void remove(String k) { prefs.edit().remove(k).apply(); }

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    void putSecret(String name, String value) {
        if (value == null || value.isEmpty()) {
            synchronized (secrets) {
                secrets.remove(name);
            }
            prefs.edit().remove("s." + name).apply();
            return;
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            synchronized (KEYSTORE) {
                c.init(Cipher.ENCRYPT_MODE, key());
            }
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(value.getBytes("UTF-8"));
            byte[] both = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, both, 0, iv.length);
            System.arraycopy(ct, 0, both, iv.length, ct.length);
            prefs.edit().putString("s." + name, Base64.encodeToString(both, Base64.NO_WRAP)).apply();
            synchronized (secrets) {
                secrets.put(name, value);
            }
        } catch (Exception e) {
            Logs.warn("store", "could not wrap secret " + name + ": " + e.getMessage());
        }
    }

    /** True when a value is stored, readable or not. */
    boolean hasSecret(String name) {
        return prefs.contains("s." + name);
    }

    String getSecret(String name) {
        synchronized (secrets) {
            if (secrets.containsKey(name)) return secrets.get(name);
        }
        String enc = prefs.getString("s." + name, null);
        if (enc == null) return null;
        // A transient keystore failure must not look like a missing secret, so
        // it is retried with a short backoff before this returns null.
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                byte[] both = Base64.decode(enc, Base64.NO_WRAP);
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                synchronized (KEYSTORE) {
                    c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, both, 0, 12));
                }
                String v = new String(c.doFinal(both, 12, both.length - 12), "UTF-8");
                synchronized (secrets) {
                    secrets.put(name, v);
                }
                return v;
            } catch (Exception e) {
                if (attempt == 3) {
                    Logs.warn("store", "could not unwrap secret " + name + ": " + e);
                    return null;
                }
                try {
                    Thread.sleep(120L * (attempt + 1));
                } catch (InterruptedException ignored) {
                }
            }
        }
        return null;
    }

    /** Masked form for display: never render a stored secret in full. */
    static String mask(String s) {
        if (s == null || s.isEmpty()) return "(not set)";
        if (s.length() <= 8) return "••••";
        return s.substring(0, 4) + "••••" + s.substring(s.length() - 4);
    }
}
