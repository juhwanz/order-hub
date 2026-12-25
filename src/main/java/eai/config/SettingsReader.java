package eai.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * 설정값을 읽으면서 잘못된 항목의 이름을 모은다.
 * 하나씩 고치고 다시 실행하지 않도록 한 번에 모두 알려 준다. 값은 비밀번호일 수 있어 알려 주지 않는다.
 */
final class SettingsReader {

    private static final int MAX_PORT = 65535;

    private final Properties properties;
    private final List<String> invalidKeys = new ArrayList<>();

    SettingsReader(Properties properties) {
        this.properties = properties;
    }

    String required(String key) {
        String value = value(key);
        if (value.isEmpty()) {
            invalidKeys.add(key);
        }
        return value;
    }

    String optional(String key, String defaultValue) {
        String value = value(key);
        return value.isEmpty() ? defaultValue : value;
    }

    int positiveInt(String key, int defaultValue) {
        return intAtLeast(1, key, defaultValue);
    }

    int intAtLeast(int min, String key, int defaultValue) {
        return intInRange(key, optional(key, String.valueOf(defaultValue)), min, Integer.MAX_VALUE);
    }

    int port(String key, int defaultValue) {
        return intInRange(key, optional(key, String.valueOf(defaultValue)), 1, MAX_PORT);
    }

    int requiredPort(String key) {
        return intInRange(key, value(key), 1, MAX_PORT);
    }

    Duration seconds(String key, int defaultValue) {
        return Duration.ofSeconds(positiveInt(key, defaultValue));
    }

    void throwIfInvalid() throws ConfigException {
        if (!invalidKeys.isEmpty()) {
            throw new ConfigException("설정값이 없거나 잘못되었습니다: " + String.join(", ", invalidKeys));
        }
    }

    private String value(String key) {
        return properties.getProperty(key, "").strip();
    }

    private int intInRange(String key, String value, int min, int max) {
        try {
            int number = Integer.parseInt(value);
            if (number >= min && number <= max) {
                return number;
            }
        } catch (NumberFormatException e) {
            // 숫자가 아닌 값도 아래에서 잘못된 항목으로 모은다.
        }
        invalidKeys.add(key);
        return 0;
    }
}
