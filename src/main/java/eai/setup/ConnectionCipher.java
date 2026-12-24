package eai.setup;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

/**
 * 과제가 정한 방식으로 접속 정보를 푼다.
 * ECB는 같은 내용이 같은 암호문이 되는 약점이 있다. 직접 고른다면 GCM을 쓰겠지만, 보내는 쪽이 정한 방식을 따라야 풀 수 있다.
 */
final class ConnectionCipher {

    private static final int AES_128_KEY_BYTES = 16;

    private final SecretKeySpec key;

    /** 전화번호는 API에 보낸 문자열과 글자 하나까지 같아야 한다. */
    ConnectionCipher(String phoneNumber) throws GeneralSecurityException {
        byte[] hash = MessageDigest.getInstance("SHA-1").digest(phoneNumber.getBytes(StandardCharsets.UTF_8));
        this.key = new SecretKeySpec(Arrays.copyOf(hash, AES_128_KEY_BYTES), "AES");
    }

    String decrypt(String base64) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, key);
        return new String(cipher.doFinal(Base64.getDecoder().decode(base64)), StandardCharsets.UTF_8);
    }
}
