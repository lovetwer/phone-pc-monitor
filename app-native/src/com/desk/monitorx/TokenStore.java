package com.desk.monitorx;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 敏感字符串（配对 token / 电源口令）的本机加密存储。
 *
 * 密钥放在 AndroidKeyStore（硬件/系统托管，导不出），密文以 "enc1:" 前缀存进
 * SharedPreferences —— 就算 monitorx.xml 被 root 读走，拿到的也是密文。
 * 老明文（无前缀）读取时原样返回，下一次 Cfg.save() 自动迁移成密文。
 * 任何一步失败（个别 ROM 的 KeyStore 不可用）都退回明文，绝不因加密把用户锁在门外。
 */
public final class TokenStore {
    private static final String ALIAS = "monitorx_cfg_key";
    private static final String PREFIX = "enc1:";

    private TokenStore() {}

    public static boolean isEncrypted(String s) {
        return s != null && s.startsWith(PREFIX);
    }

    public static String encrypt(String plain) {
        if (plain == null || plain.isEmpty()) return "";
        if (isEncrypted(plain)) return plain;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = c.getIV();
            byte[] ct = c.doFinal(plain.getBytes("UTF-8"));
            return PREFIX
                    + Base64.encodeToString(iv, Base64.NO_WRAP) + ":"
                    + Base64.encodeToString(ct, Base64.NO_WRAP);
        } catch (Exception e) {
            return plain;   // 退回明文（与旧行为一致），不阻断使用
        }
    }

    public static String decrypt(String stored) {
        if (stored == null) return "";
        if (!isEncrypted(stored)) return stored;   // 老明文
        try {
            String body = stored.substring(PREFIX.length());
            int i = body.indexOf(':');
            if (i < 0) return "";
            byte[] iv = Base64.decode(body.substring(0, i), Base64.NO_WRAP);
            byte[] ct = Base64.decode(body.substring(i + 1), Base64.NO_WRAP);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            return new String(c.doFinal(ct), "UTF-8");
        } catch (Exception e) {
            // 密钥丢失（卸载重装/清数据后旧密文残留等）：按未配对处理，上层会引导重新配对
            return "";
        }
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            return (SecretKey) ks.getKey(ALIAS, null);
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return kg.generateKey();
    }
}
