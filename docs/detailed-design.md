# 상세 설계

코드를 만들 때 필요한 클래스, 인터페이스, SQL, 오류 처리를 정한다. 업무 규칙은 [interfaces.md](interfaces.md)에 있다.

## 클래스

| 패키지 | 클래스 | 역할 |
| --- | --- | --- |
| `eai` | `Main` | 설정 읽기, 객체 연결, 시작과 종료 |
| `eai.config` | `AppConfig` | 프로필별 설정 읽기와 검증. 출력할 때 비밀 정보를 가림 |
| | `Profile` | 실행 옵션을 해석해 읽을 파일을 정함 |
| | `SettingsReader` | 값을 읽으며 잘못된 항목 이름을 모음 |
| | `ConfigException` | 설정 오류 |
| | `LogFiles` | 로그를 콘솔과 함께 파일에도 남김 |
| `eai.setup` | `FetchSettings` | 접속 API를 호출해 설정 파일을 만드는 별도 프로그램 |
| | `ConnectionResponse` | 응답 JSON → 설정 항목과 샘플 XML |
| | `ConnectionCipher` | 과제가 정한 방식의 복호화 |
| | `SetupException` | 접속 정보를 받지 못한 오류 |
| `eai.adapter.in` | `HttpApi` | 요청 분기, 본문 크기와 겹친 주문 수 제한, JSON 응답. 이력 조회는 처리할 순서가 없어 흐름 없이 `HistoryStore`를 바로 부른다 |
| | `ShipmentScheduler` | IF-03 주기 실행. 예외를 잡아 다음 실행을 지킴 |
| `eai.flow` | `OrderFlow` | IF-01 |
| | `OrderResult` | IF-01의 처리 결과. HTTP 상태 코드는 `HttpApi`가 정한다. 새로 저장했는지, 전에 저장된 것을 확인만 했는지도 담는다 |
| | `AccountingFlow` | IF-02 |
| | `AccountingResult` | IF-02의 처리 결과. HTTP 상태 코드는 `HttpApi`가 정한다 |
| | `ShipmentFlow` | IF-03 |
| | `OrderStore`, `ShipmentStore`, `AccountingFileSender`, `StoreFactory` | 외부 접속용 인터페이스 |
| | `StoreException`, `FileSendException` | 외부 접속 오류 |
| `eai.adapter.out` | `JdbcOrderStore`, `JdbcShipmentStore` | JDBC 구현 |
| | `JdbcSession` | 두 JDBC 구현이 함께 쓰는 연결 하나. 시간 제한, 커밋, 롤백, 오류 구분 |
| | `FtpAccountingFileSender` | FTP 구현. 업로드 후 크기 확인까지 담당 |
| `eai.transform` | `OrderXmlParser` | 본문 → 주문자와 상품 목록(`OrderXml`) |
| | `OrderAssembler` | `USER_ID` 연결, 검증, 제외 목록 생성. 결과는 `AssembledOrders` |
| | `InvalidXmlException` | 본문 전체를 읽을 수 없는 오류 |
| | `OrderIdSequence` | 다음 `ORDER_ID` 계산 |
| | `ShipmentMapper` | 주문 → 배송. 배송 ID를 주문 ID와 같게 정한다 |
| | `OrderCsvWriter` | 주문 목록 → CSV |
| `eai.model` | `OrderContent` | 번호를 받기 전의 주문 내용 6개 항목. 이미 저장된 주문과 비교할 때도 쓴다 |
| | `Order`, `Shipment` | 데이터 (`record`). `Order`의 생성 일시는 회계 파일에만 필요해 `findAll`로 조회할 때만 채운다 |
| `eai.history` | `HistoryStore` | 이력 저장과 조회 인터페이스 |
| | `H2HistoryStore` | H2 구현. 시작할 때 테이블 생성 |
| | `HistoryEntry`, `Reservation`, `HistoryException` | 이력 한 줄, 같은 본문이 예약한 번호, 이력 DB 오류 |

## 인터페이스

```java
/** 연결을 하나 열어 저장소를 만든다. 요청이나 실행 한 번마다 열고 닫는다. */
public interface StoreFactory<T extends AutoCloseable> {
    T open() throws StoreException;
}

public interface OrderStore extends AutoCloseable {
    /** 내 주문 중 마지막 ORDER_ID. 없으면 빈 값. */
    Optional<String> findLastOrderId() throws StoreException;
    /** 내 주문 중 번호가 범위 안에 있는 것. ORDER_ID 순서. 이전 시도에서 저장됐는지 비교할 때 쓴다. */
    List<Order> findByIdRange(String firstOrderId, String lastOrderId) throws StoreException;
    /** 한 트랜잭션으로 모두 저장하고 커밋한다. 실패하면 모두 롤백한다. */
    void insertAll(List<Order> orders) throws StoreException;
    /** 내 주문 중 STATUS가 RECEIVED인 것. ORDER_ID 순서. */
    List<Order> findReceived() throws StoreException;
    /** 내 주문 전체. ORDER_ID 순서. */
    List<Order> findAll() throws StoreException;
    /** RECEIVED일 때만 SHIPPED로 바꾸고 커밋한다. 바꿨으면 true. */
    boolean markShipped(String orderId) throws StoreException;
    @Override void close();
}

public interface ShipmentStore extends AutoCloseable {
    enum InsertResult { SAVED, ALREADY_SAVED }
    /** 저장하고 커밋한다. 내용까지 같은 배송이 이미 있으면 ALREADY_SAVED. 내용이 다르면 DUPLICATE_KEY 오류. */
    InsertResult insert(Shipment shipment) throws StoreException;
    @Override void close();
}

public interface AccountingFileSender {
    /** 한 번 올리고 목록에서 크기를 확인한다. 크기가 같으면 정상 종료. 재시도는 AccountingFlow가 맡는다. */
    void send(String fileName, byte[] content) throws FileSendException;
}

public interface HistoryStore {
    void record(HistoryEntry entry) throws HistoryException;
    /** 여러 줄을 전부 남기거나 전부 남기지 않는다. 디스크에는 한 번만 쓴다. */
    void recordAll(List<HistoryEntry> entries) throws HistoryException;
    /** 같은 본문 해시의 마지막 번호 예약. 없으면 빈 값. */
    Optional<Reservation> findLastReservation(String bodyHash) throws HistoryException;
    /** 모든 요청을 통틀어 가장 큰 예약 번호. 없으면 빈 값. */
    Optional<String> findLastReservedOrderId() throws HistoryException;
    List<HistoryEntry> findByOrderId(String orderId) throws HistoryException;
    List<HistoryEntry> findByResult(HistoryEntry.Result result, LocalDate date) throws HistoryException;
}
```

`Reservation`은 첫 번호, 마지막 번호, 끝났는지, 예약한 `TX_ID`를 담는다. 본문 해시는 `RECEIVE` 기록에만 있으므로 해시로 `TX_ID`를 찾은 뒤, 그중 마지막 `RESERVE_ID` 기록의 범위를 쓴다. 같은 범위(`REF_VALUE`)로 `ORDER_ID`가 빈 `SAVE_ORDER / SUCCESS`가 하나라도 있으면 끝난 예약이다. 본문이 다르면 범위가 겹치지 않으므로 해시는 다시 비교하지 않는다.

번호 범위는 `A001~A063`처럼 길이가 같고 서로 겹치지 않는다. 그래서 가장 큰 예약 번호는 `RESERVE_ID` 기록의 `MAX(REF_VALUE)`에서 얻는다.

`HistoryEntry`의 단계와 결과는 enum이다. 오타가 난 기록 때문에 재전송 판단이 틀리는 것을 막는다. `IF_ID`는 단계마다 하나로 정해져 있어 `Step`에서 얻는다.

지원자 키는 저장소를 만들 때 한 번 넣는다. 메서드마다 받지 않으므로 조건을 빠뜨릴 수 없다.

## 오류 구분

`StoreException`은 원인을 `kind`로 구분한다. DB마다 다른 오류 코드는 어댑터가 바꾼다. 드라이버의 오류 메시지에는 저장하려던 이름과 주소가 들어갈 수 있으므로, 원인 예외를 담지 않고 SQLState와 오류 코드만 옮긴다.

| `kind` | 뜻 | IF-01 | IF-03 |
| --- | --- | --- | --- |
| `CONNECTION` | 접속 실패(원인과 관계없이 모두), 연결 끊김, 시간 초과 | 500 `ORDER_SAVE_FAILED` | 이번 실행 종료 |
| `DUPLICATE_KEY` | PK 중복 | 예약 범위의 주문과 비교. 모두 같으면 저장된 것으로 보고, 다르면 500 `HISTORY_MISMATCH`. 비교할 주문을 조회하지 못하면 500 `RESULT_UNKNOWN` | 저장된 내용이 다르면 `FAIL` |
| `COMMIT_UNKNOWN` | 커밋 호출 중 오류 | `UNKNOWN` 기록 후 500 `RESULT_UNKNOWN` | `UNKNOWN` 기록 후 이번 실행 종료 |
| `OTHER` | 그 밖의 DB 오류 | 500 `ORDER_SAVE_FAILED` | `FAIL` 기록 후 다음 주문 |

IF-03에서 접속하거나 주문을 조회하다 난 오류는 `kind`와 관계없이 이번 실행을 끝낸다. 표의 `OTHER`는 주문 하나를 처리하다 난 오류다.

IF-01에서 끝나지 않은 예약이 있으면 `CONNECTION`과 `OTHER`도 `UNKNOWN` 기록 후 500 `RESULT_UNKNOWN`이다. 이전 시도에서 저장됐을 수 있기 때문이다.

`FileSendException`은 `NOT_COMPLETED`(온전히 올라가지 않은 것이 확실함. 재시도 가능)와 `UNKNOWN`(확실하지 않음, 재시도 안 함)으로 구분한다. `StoreException`처럼 원인 예외를 담지 않고 예외 종류와 FTP 응답 코드만 옮긴다.

`FTPClient`는 목록 조회를 거부당하면 예외 없이 빈 목록을 주고, 해석하지 못한 줄은 알리지 않고 뺀다. 그대로 믿으면 올라간 파일을 없다고 보고 또 올리게 된다. 그래서 응답 코드를 따로 확인하고, 읽지 못한 줄이 있으면 파일이 없다고 단정하지 않는다. 전송이나 목록 조회 중 연결에 문제가 생기면 쓰던 연결을 닫고 새 연결로 한 번 더 확인한다. 쓰던 연결은 늦게 온 응답을 다음 명령의 답으로 읽을 수 있기 때문이다. 목록 형식은 `SYST`의 답으로 정하므로, 모르는 형식이면 파일을 올리기 전에 멈춘다.

예상하지 못한 예외는 HTTP 요청이면 500 `INTERNAL_ERROR`로 응답하고 로그에 남긴다. IF-01에서 번호를 예약한 뒤라면 `RESULT_UNKNOWN`이다. IF-02에서 파일을 올리다 났으면 올라갔을 수 있으므로 `FTP_RESULT_UNKNOWN`이다. IF-03은 그 주문을 `UNKNOWN`으로 남기고 다음 주문으로 넘어간다. 오류 메시지에 SQL, 접속 주소, 개인정보를 넣지 않는다.

## SQL

```sql
-- OrderStore
SELECT MAX(ORDER_ID) FROM ORDER_TB WHERE APPLICANT_KEY = ?;

SELECT ORDER_ID, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE
FROM ORDER_TB WHERE APPLICANT_KEY = ? AND ORDER_ID BETWEEN ? AND ? ORDER BY ORDER_ID;

INSERT INTO ORDER_TB
  (ORDER_ID, APPLICANT_KEY, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE, STATUS)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED');

SELECT ORDER_ID, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE
FROM ORDER_TB WHERE APPLICANT_KEY = ? AND STATUS = 'RECEIVED' ORDER BY ORDER_ID;

SELECT ORDER_ID, USER_ID, ITEM_ID, NAME, ADDRESS, ITEM_NAME, PRICE, CREATE_TIME
FROM ORDER_TB WHERE APPLICANT_KEY = ? ORDER BY ORDER_ID;

UPDATE ORDER_TB SET STATUS = 'SHIPPED'
WHERE ORDER_ID = ? AND APPLICANT_KEY = ? AND STATUS = 'RECEIVED';

-- ShipmentStore
INSERT INTO SHIPMENT_TB (SHIPMENT_ID, APPLICANT_KEY, ORDER_ID, ITEM_ID, ADDRESS)
VALUES (?, ?, ?, ?, ?);

SELECT ORDER_ID, ITEM_ID, ADDRESS FROM SHIPMENT_TB WHERE SHIPMENT_ID = ? AND APPLICANT_KEY = ?;
```

ID는 자릿수가 같아서 `MAX`로 마지막 번호를 구할 수 있다.

이력 테이블:

```sql
CREATE TABLE IF NOT EXISTS INTERFACE_HISTORY (
    HISTORY_ID BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    TX_ID      VARCHAR(36)  NOT NULL,
    IF_ID      VARCHAR(5)   NOT NULL,
    ORDER_ID   VARCHAR(100),
    STEP       VARCHAR(20)  NOT NULL,
    RESULT     VARCHAR(10)  NOT NULL,
    REF_VALUE  VARCHAR(200),
    MESSAGE    VARCHAR(500),
    CREATED_AT TIMESTAMP    NOT NULL
);
CREATE INDEX IF NOT EXISTS IX_HISTORY_ORDER  ON INTERFACE_HISTORY (ORDER_ID, CREATED_AT);
CREATE INDEX IF NOT EXISTS IX_HISTORY_RESULT ON INTERFACE_HISTORY (RESULT, CREATED_AT);
CREATE INDEX IF NOT EXISTS IX_HISTORY_REF    ON INTERFACE_HISTORY (REF_VALUE);
CREATE INDEX IF NOT EXISTS IX_HISTORY_TX     ON INTERFACE_HISTORY (TX_ID);
```

`CREATED_AT`은 프로그램이 한국 시간으로 넣는다. 조회 결과는 `HISTORY_ID` 순서로 돌려준다.

`REF_VALUE`와 `MESSAGE`가 길면 컬럼 길이에 맞게 자른다. 제외된 상품의 ID가 길어도 이력 저장이 실패하지 않게 하기 위해서다.

## 동시 처리

| 작업 | 방식 |
| --- | --- |
| HTTP 요청 | 고정 크기 스레드 풀. 본문을 30초 안에 받지 못하면 끊는다. 서버를 만들기 전에 시스템 속성 `sun.net.httpserver.maxReqTime`을 초 단위로 넣는다. 실행 옵션으로 이미 넣었으면 그 값을 쓴다. 본문을 다 받은 뒤에는 처리가 오래 걸려도 끊지 않는다. 스레드를 기다리는 시간도 30초에 들어간다 |
| IF-01 | `OrderFlow`의 잠금으로 한 번에 하나씩. 해시 확인부터 저장 이력까지 포함. 처리 중이거나 기다리는 요청이 `server.threads - 2`개를 넘으면 `HttpApi`가 거절 |
| IF-02 | `AccountingFlow`에서 한 번에 하나씩. 파일명이 겹치지 않게 함. 처리 중에 온 요청은 기다리지 않고 거절 |
| IF-03 | 전용 스레드 하나 |
| 이력 DB | 작업마다 연결을 열고 닫음. 이와 별도로 연결 하나를 종료할 때까지 열어 둠 |
| 프로그램 중복 실행 | 같은 이력 DB 파일은 한 프로세스만 열 수 있음. 두 번째 프로그램은 시작하지 못함 |

IF-02가 겹친 요청을 기다리게 하지 않는 이유: 기다리는 요청도 HTTP 스레드를 하나씩 차지한다. 답하지 않는 FTP로 재현해 보니, 기다리게 했을 때는 회계 요청 4개(그때의 기본 스레드 수)가 겹치자 주문 요청이 약 31초 뒤 응답도 로그도 없이 끊겼다. 거절하면 회계 전달은 스레드를 하나만 오래 차지한다. ([ADR-0017](adr/0017-reject-overlapping-accounting.md))

IF-01은 겹친 요청을 기다리게 하되 수를 제한한다. 주문 DB가 멈췄을 때 주문이 스레드를 모두 차지하면 이력도 조회할 수 없기 때문이다. 회계 요청 하나와 이력 조회 하나가 쓸 스레드를 남기므로 `server.threads`가 3보다 작으면 시작하지 않는다. 제한은 HTTP 스레드를 지키려는 것이라 `OrderFlow`가 아니라 `HttpApi`에 둔다. ([ADR-0018](adr/0018-limit-waiting-orders.md))

이력 DB 연결 하나를 계속 열어 두는 이유: H2는 마지막 연결이 닫히면 DB를 닫고 파일 잠금도 푼다. 그 사이에 두 번째 프로그램이 시작할 수 있다. `AUTO_SERVER`는 여러 프로세스의 접속을 허용하므로 쓰지 않는다. ([ADR-0010](adr/0010-single-process-by-history-lock.md))

이력을 저장할 때마다 `CHECKPOINT SYNC`를 실행한다. 함께 남길 여러 건은 한 트랜잭션으로 저장하고 한 번만 실행한다. 건수에 한계가 없는 `VALIDATE`는 메모리가 부족해지지 않도록 1,000건씩 나눈다. ([ADR-0015](adr/0015-write-history-together.md)) H2는 기본적으로 커밋한 내용을 파일에 조금 늦게 쓴다. 그 사이에 멈추면 IF-01의 번호 예약이 사라져 같은 번호로 다시 저장할 수 없다. 이 명령은 디스크에 실제로 쓸 때까지 기다리므로 정전에도 대비할 수 있다. 개발 PC에서 한 번에 약 5ms가 걸린다. 프로그램 강제 종료는 테스트로 확인했다. 정전은 디스크 쓰기를 요청하는 것까지만 확인했고, 디스크가 요청을 지키지 않거나 고장 나면 막을 수 없다.

`JdbcSession`은 연결을 닫기 전에 항상 롤백한다. Oracle은 자동 커밋을 끈 연결을 그냥 닫으면 커밋하기 때문이다.

DB 시간 제한은 Oracle 드라이버의 접속 속성(`oracle.net.CONNECT_TIMEOUT`, `oracle.jdbc.ReadTimeout`, 밀리초)으로 건다. H2는 모르는 속성이 있으면 접속을 거부하므로 넣지 않는다. 응답하지 않는 로컬 소켓에 접속해 보니 `CONNECT_TIMEOUT`은 TCP 연결까지만 적용되고, 로그인 응답을 기다리는 시간은 `ReadTimeout`만 끊었다. 둘 다 있어야 한다.

Oracle 드라이버는 포트가 닫혀 있을 때 접속 오류를 뜻하는 SQLState `08`이 아니라 `66000`을 준다. 그래서 접속하다 난 오류는 코드를 보지 않고 모두 `CONNECTION`으로 본다.

FTP도 제어 연결과 데이터 연결에 접속 제한과 응답 제한을 모두 건다.

데이터를 **보내는** 동안에는 Java 소켓에 시간 제한이 없다. 연결은 유지한 채 데이터를 받지 않는 가짜 서버에 올려 보니, 파일이 소켓 버퍼보다 크면(이 PC에서는 300KB와 600KB 사이) 끝나지 않았다. 그러면 이후 회계 요청이 다시 켤 때까지 모두 409를 받는다. 그래서 `FtpAccountingFileSender`가 올리는 동안 다른 스레드로 남은 양을 응답 제한 시간마다 확인하고, 그사이 조금도 줄지 않았으면 업로드용 데이터 연결을 닫는다. 막힌 쓰기는 소켓을 닫아야만 풀린다. 멈춘 뒤 끊을 때까지 제한 시간의 1~2배(기본 30~60초)가 걸린다. 느려도 보내고 있으면 끊지 않는다. 끊은 뒤에는 다른 전송 오류처럼 목록으로 결과를 정한다.

단일 JAR에는 두 드라이버의 등록 파일(`META-INF/services/java.sql.Driver`)이 하나만 들어갈 수 있다. 드라이버에 든 파일은 빼고, 둘을 모두 적은 `src/main/resources`의 파일을 넣는다.

## 시작과 종료

시작: 설정 검증 → 이력 테이블 준비 → 결과 없이 멈춘 번호 예약과 회계 업로드를 `UNKNOWN`으로 기록 → 객체 연결 → HTTP 서버 → 스케줄러. 설정이 틀리거나 이력 DB를 열 수 없으면 시작하지 않는다. 주문 DB, 운송 DB, FTP는 시작할 때 접속되지 않아도 된다.

종료: HTTP 서버와 스케줄러가 새 작업을 받지 않게 하고, 받은 요청이 응답까지, 배송 전달이 처리 중인 주문까지 마치기를 **합쳐서** 최대 60초 기다린 뒤 **이력 DB를 마지막에 닫는다.** HTTP는 스레드 풀을 먼저 `shutdown()`하고 다 끝난 뒤 `HttpServer.stop(0)`을 부른다. 순서를 바꾸면 처리 중인 연결까지 끊긴다. H2는 기본적으로 종료 신호를 받으면 스스로 DB를 닫아 처리 중인 작업의 이력이 빠질 수 있으므로, 주소에 `DB_CLOSE_ON_EXIT=FALSE`를 넣는다. 로컬의 주문 DB와 운송 DB도 H2라서 같다. 저장 도중에 종료 신호를 보내 보니, 이 값이 없으면 저장이 실패하고 있으면 끝까지 저장됐다.

**작업 스레드를 중단시키지 않는다.** `shutdownNow()`나 `interrupt()`를 쓰지 않고 `shutdown()` 뒤에 기다린다. 이력을 쓰는 중에 중단 신호를 받으면 H2가 파일을 닫아 버려, 그 기록이 실패하고 중복 실행을 막는 파일 잠금도 풀린다(직접 확인함).

## HTTP 본문과 응답

- **본문을 끝까지 받은 요청만 처리한다.** 도중에 끊기면 `HttpServer`가 `IOException`을 던진다. 잘린 본문도 올바른 XML일 수 있으므로 로그만 남기고 응답 없이 닫는다.
- **5MB를 넘는 나머지는 읽어서 버린 뒤 413으로 답한다.** 읽지 않고 닫으면 보내던 쪽은 연결 오류만 보고 응답을 받지 못한다. 메모리에는 5MB까지만 담고, 30초 제한도 그대로 적용된다.
- 흐름까지 가지 않은 요청(404, 405, 413, `INVALID_PARAMETER`, `ORDER_BUSY`, 끊긴 본문)과 이력을 조회하다 난 오류는 이력 없이 로그에만 남긴다. 이때도 거래 ID를 만들어 로그와 응답에 같이 넣는다.
- 응답 JSON은 만들면서 바로 보낸다. 제외 목록이 수십만 건이면 전부 만들어 두는 데 수십 MB가 더 든다. 이력 조회도 항목을 보낼 때 한 건씩 바꾼다.
- **남은 한계**: 보낸 쪽이 응답을 읽지 않고 버티면 그 스레드가 계속 묶인다. 제외 목록이나 이력 조회 결과가 커서 응답이 소켓 버퍼를 넘을 때만 생긴다. 이력 조회로 재현해 보니, 스레드가 4개일 때 읽지 않는 연결 4개가 4,000건씩 조회할 때는 다른 요청에 답했고 8,000건씩일 때는 답하지 못했다. 이때는 주문도 받지 못한다. 샘플 하나를 끝까지 처리하면 하루 이력은 300건이 안 된다. `HttpServer`의 응답 시간 제한(`sun.net.httpserver.maxRspTime`)은 처리 시간까지 함께 재므로, 오래 걸리는 정상 요청도 끊을 수 있어 넣지 않았다. 서버를 `127.0.0.1`에만 열어 위험이 작다고 본다.

## 메모리

`-Xmx512m -XX:+ExitOnOutOfMemoryError`로 실행한다.

- **512MB**: 5MB를 빈 `<ITEM/>`(약 75만 건)으로 채운 요청 6개(기본 스레드 수)를 동시에 보내면 4개는 처리하고 2개는 503으로 거절했다. 제외 상품이 약 75만 건인 XML을 저장한 뒤 다시 6개를 보낸 409 응답도 같았다. `server.threads`를 늘리면 다시 잰다. 요청 하나는 256MB로도 처리했고, 128MB에서는 메모리가 부족했다.
- **이력 조회**: 하루치 실패 75만 건(응답 158MB)을 요청 5개로 동시에 조회해도 512MB로 처리했다. **6개를 동시에 조회하면 메모리가 부족해 프로그램이 끝났다.** 샘플 하나를 처리한 하루 이력은 300건이 안 되어 생기기 어렵다고 보고 막지 않았다. 요청 하나는 300만 건(612MB)도 처리했다. 조회 건수에 제한이 없어 어느 선을 넘으면 메모리가 부족해 프로그램이 끝날 수 있다. 실제로 운영한다면 나눠 조회하게 해야 한다.
- **메모리가 부족하면 바로 끝낸다.** 이력 DB가 닫힌 채 요청을 계속 받을 수 있기 때문이다. 강제 종료와 같으므로 다시 켜고 같은 XML을 보내면 된다. H2가 이 오류를 다른 예외로 바꿀 수 있어 코드에서 잡지 않고 JVM 옵션을 쓴다.

## 로그

`java.util.logging`으로 콘솔과 `logs/order-hub-번호.log`에 남긴다. 파일은 10MB마다 바꾸고 5개까지 보관한다. 로그 파일을 만들 수 없으면 시작하지 않는다. Java는 종료 신호를 받으면 로그부터 닫으므로, 마무리 작업의 로그가 남도록 `LogFiles`가 이를 막는다. 이 설정은 로그를 처음 쓰기 전에만 넣을 수 있고 Oracle 드라이버도 로드될 때 로그를 쓰므로, DB에 접속하기 전에 `LogFiles`를 시작한다. 순서가 바뀌면 프로그램이 시작하지 않는다. 거래 ID, 인터페이스, 단계, 결과, 걸린 시간을 적는다. 이름, 주소, 비밀번호, 요청 본문은 적지 않는다.
