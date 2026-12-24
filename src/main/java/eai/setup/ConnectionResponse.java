package eai.setup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.Properties;

/** 접속 API의 응답을 풀어 설정 항목으로 바꾼 결과. */
record ConnectionResponse(Properties settings, byte[] sampleXml) {

    static ConnectionResponse parse(byte[] json, String phoneNumber) throws SetupException {
        JsonNode root;
        try {
            root = new ObjectMapper().readTree(json);
        } catch (IOException e) {
            throw new SetupException("응답이 JSON이 아닙니다.", e);
        }
        try {
            ConnectionCipher cipher = new ConnectionCipher(phoneNumber);
            Properties settings = new Properties();
            settings.setProperty("applicant.key", text(root, "APPLICANT_KEY"));
            putDatabase(settings, "order.db", root, "ORDER_TB_CONN", cipher);
            putDatabase(settings, "shipment.db", root, "SHIPMENT_TB_CONN", cipher);
            settings.setProperty("ftp.host", decrypt(root, "FTP_CONN", "URL", cipher));
            settings.setProperty("ftp.port", decrypt(root, "FTP_CONN", "PORT", cipher));
            settings.setProperty("ftp.user", decrypt(root, "FTP_CONN", "ID", cipher));
            settings.setProperty("ftp.password", decrypt(root, "FTP_CONN", "PASSWORD", cipher));
            settings.setProperty("ftp.directory", decrypt(root, "FTP_CONN", "PATH", cipher));

            // 한글로 바꿨다가 다시 저장하면 깨질 수 있으므로 바이트 그대로 둔다.
            byte[] sample = Base64.getMimeDecoder().decode(text(root, "SAMPLE_DATA"));
            return new ConnectionResponse(settings, sample);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new SetupException("접속 정보를 풀 수 없습니다. API에 보낸 전화번호가 맞는지 확인하세요.", e);
        }
    }

    private static void putDatabase(
            Properties settings, String prefix, JsonNode root, String group, ConnectionCipher cipher)
            throws SetupException, GeneralSecurityException {
        settings.setProperty(prefix + ".url", decrypt(root, group, "URL", cipher));
        settings.setProperty(prefix + ".user", decrypt(root, group, "ID", cipher));
        settings.setProperty(prefix + ".password", decrypt(root, group, "PASSWORD", cipher));
    }

    private static String decrypt(JsonNode root, String group, String name, ConnectionCipher cipher)
            throws SetupException, GeneralSecurityException {
        return cipher.decrypt(text(root.path(group), name));
    }

    private static String text(JsonNode parent, String name) throws SetupException {
        String value = parent.path(name).asText();
        if (value.isBlank()) {
            throw new SetupException("응답에 필요한 항목이 없습니다: " + name);
        }
        return value;
    }

    /** record의 기본 toString은 비밀번호까지 보여 준다. */
    @Override
    public String toString() {
        return "ConnectionResponse[***]";
    }
}
