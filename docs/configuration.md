# 설정과 실행 환경

## 파일

| 파일 | 내용 | Git |
| --- | --- | --- |
| `config/local.properties` | 로컬 실행 설정. 만든 값만 있음 | 포함 |
| `config/provided.example.properties` | 제공 환경 설정의 양식. 값은 비움 | 포함 |
| `secrets/provided.properties` | 실제 접속 정보 | **제외** |

파일은 UTF-8로 읽는다. 지원자 이름이 한글이기 때문이다.

## 프로필

| 실행 | 읽는 파일 |
| --- | --- |
| 지정 안 함 또는 `--profile=local` | `config/local.properties` |
| `--profile=provided` | `secrets/provided.properties` |

- `local`에서는 DB 주소가 `jdbc:h2:file:` 또는 `jdbc:h2:mem:`으로 시작하고 FTP가 `localhost` 또는 `127.0.0.1`일 때만 시작한다. 실수로 제공 환경에 연결하는 것을 막는다. H2도 `tcp`나 `ssl` 주소는 다른 컴퓨터에 접속할 수 있어 거부한다.
- 모르는 실행 옵션이 있으면 시작하지 않는다. 오타 때문에 의도와 다른 프로필로 실행되는 것을 막는다.
- 이력 파일은 프로필마다 나눈다. 로컬에서 보낸 샘플의 해시가 남아 제공 환경에서 409로 막히지 않게 하기 위해서다.
- 필수 항목이 없거나 숫자 항목이 1보다 작으면 항목 이름만 알려 주고 시작하지 않는다. 값은 출력하지 않는다.

## 항목

| 항목 | 기본값 | 설명 |
| --- | --- | --- |
| `server.port` | `8080` | HTTP 포트. `127.0.0.1`에만 연다 |
| `server.threads` | `4` | HTTP 스레드 수 |
| `applicant.key` | 필수 | 지원자 키 |
| `applicant.name` | 필수 | 회계 파일명에 넣을 한글 이름 |
| `shipment.interval.seconds` | `300` | 배송 전달 주기 |
| `order.db.url`, `order.db.user`, `order.db.password` | 필수 | 주문 DB |
| `shipment.db.url`, `shipment.db.user`, `shipment.db.password` | 필수 | 운송 DB. 지금은 주문 DB와 값이 같아도 따로 적는다 |
| `ftp.host`, `ftp.port`, `ftp.user`, `ftp.password` | 필수 | 회계 FTP |
| `ftp.directory` | 필수 | 업로드 폴더 |
| `ftp.attempts` | `3` | 최대 업로드 시도 횟수 |
| `history.db.path` | `data/프로필/history` | 이력 DB 파일 |
| `timeout.connect.seconds` | `10` | DB와 FTP 접속 제한 시간 |
| `timeout.response.seconds` | `30` | DB와 FTP 응답 제한 시간 |

FTP는 수동(passive) 모드, 바이너리 전송, UTF-8 파일명으로 쓴다.

## 로컬 환경

제공 환경 대신 H2와 테스트용 FTP를 쓴다. **주문 DB와 운송 DB는 서로 다른 H2 DB로 만든다.** 제공 환경은 둘이 같은 DB라서, DB가 나뉘어도 동작한다는 설계는 로컬에서만 증명할 수 있다. 테스트용 코드는 `src/test`에만 두고 제출용 JAR에 넣지 않는다.

| 명령 | 하는 일 |
| --- | --- |
| `./gradlew test` | 단위 테스트와 로컬 통합 테스트 |
| `./gradlew runLocal` | 테스트용 FTP를 띄우고, 테이블을 준비한 뒤 `local` 프로필로 실행 |
| `./gradlew build` | 실행할 수 있는 JAR 생성. 라이브러리를 포함한다 |

`runLocal`은 가짜 주문 XML도 `data/local/sample-orders.xml`에 만든다. 테스트용 FTP는 제어 포트와 수동 모드 데이터 포트를 루프백에 연다. 새 파일 업로드와 목록 조회를 지원하며, 올린 파일은 종료 시 사라진다.

파일 DB 내용은 종료 후에도 남는다. 메모리 DB를 쓰려면 `jdbc:h2:mem:order;MODE=Oracle`처럼 URL에 이름을 지정한다. `runLocal`은 DB 연결을 실행 중에 유지하므로 애플리케이션이 접속을 끊었다 다시 열어도 테이블과 데이터가 남아 있다. 끝낼 때는 Ctrl+C를 누른다.

로컬 테이블은 제공 DB에서 확인한 구조를 따른다. `ORDER_TB`는 주문 DB에, `SHIPMENT_TB`는 운송 DB에 만든다.

```sql
CREATE TABLE ORDER_TB (
    ORDER_ID      VARCHAR2(100) NOT NULL,
    APPLICANT_KEY VARCHAR2(100) NOT NULL,
    USER_ID       VARCHAR2(100),
    ITEM_ID       VARCHAR2(100),
    NAME          VARCHAR2(100),
    ADDRESS       VARCHAR2(100),
    ITEM_NAME     VARCHAR2(100),
    PRICE         VARCHAR2(100),
    STATUS        VARCHAR2(100),
    CREATE_TIME   TIMESTAMP(6) DEFAULT SYSDATE,
    PRIMARY KEY (ORDER_ID, APPLICANT_KEY),
    CHECK (REGEXP_LIKE(ORDER_ID, '^[A-Z][0-9]{3}$'))
);

CREATE TABLE SHIPMENT_TB (
    SHIPMENT_ID   VARCHAR2(100) NOT NULL,
    APPLICANT_KEY VARCHAR2(100) NOT NULL,
    ORDER_ID      VARCHAR2(100),
    ITEM_ID       VARCHAR2(100),
    ADDRESS       VARCHAR2(100),
    CREATE_DATE   TIMESTAMP(6) DEFAULT SYSDATE,
    PRIMARY KEY (SHIPMENT_ID, APPLICANT_KEY),
    CHECK (REGEXP_LIKE(SHIPMENT_ID, '^[A-Z][0-9]{3}$'))
);
```

키가 아닌 컬럼의 필수 여부는 제공 DB에서 따로 확인하지 않았다. 프로그램이 필수값을 검증하므로 빈 값은 저장되지 않는다.
