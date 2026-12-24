package eai.local;

import java.sql.DriverManager;
import java.sql.SQLException;

/** 다른 프로세스에서 DB를 여는 상황을 만들기 위한 프로그램. 종료 코드: 0은 성공, 그 밖은 실패. */
final class OpenDatabase {

    static final int LOCKED = 3;

    private static final int H2_ALREADY_OPEN = 90020;

    private OpenDatabase() {
    }

    public static void main(String[] args) {
        try {
            DriverManager.getConnection(args[0]).close();
        } catch (SQLException e) {
            System.exit(e.getErrorCode() == H2_ALREADY_OPEN ? LOCKED : 1);
        }
    }
}
