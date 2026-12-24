package eai.config;

import java.nio.file.Path;

/** 어디에 연결할지 정한다. 지정하지 않으면 항상 LOCAL이다. */
public enum Profile {

    LOCAL("local", Path.of("config", "local.properties")),
    PROVIDED("provided", Path.of("secrets", "provided.properties"));

    private final String label;
    private final Path file;

    Profile(String label, Path file) {
        this.label = label;
        this.file = file;
    }

    Path file() {
        return file;
    }

    /** 오타를 무시하고 LOCAL로 시작하면 사용자가 착각할 수 있으므로 모르는 옵션은 거부한다. */
    static Profile fromArgs(String[] args) throws ConfigException {
        return switch (String.join(" ", args)) {
            case "", "--profile=local" -> LOCAL;
            case "--profile=provided" -> PROVIDED;
            default -> throw new ConfigException(
                    "실행 옵션은 --profile=local 또는 --profile=provided 하나만 쓸 수 있습니다.");
        };
    }

    @Override
    public String toString() {
        return label;
    }
}
