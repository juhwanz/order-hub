# 설정과 실행 환경

## 파일

| 파일 | 내용 | Git |
| --- | --- | --- |
| `config/local.properties` | 로컬 실행 설정. 만든 값만 있음 | 포함 |
| `config/provided.example.properties` | 제공 환경 설정의 양식. 값은 비움 | 포함 |
| `secrets/provided.properties` | 실제 접속 정보 | **제외** |

파일은 UTF-8로 읽는다. 지원자 이름이 한글이기 때문이다.

## 접속 정보 받기

`secrets/provided.properties`를 만드는 도구다. **사용자만** 터미널에서 직접 실행한다. ([ADR-0013](adr/0013-fetch-settings-tool.md))

```bash
./gradlew build
java -cp build/libs/order-hub.jar eai.setup.FetchSettings
```

1. 접속 API 주소, 이름, 전화번호, 이메일, API 계정을 입력한다. 과제 자료에 있는 값이며 어디에도 저장하지 않는다. 이름만 설정 파일의 `applicant.name`에 들어간다.
2. 전화번호를 UTF-8 바이트로 바꿔 SHA-1로 해싱하고, 앞 16바이트를 AES 키로 쓴다. 전화번호는 API에 보낸 것과 `-`까지 같아야 한다.
3. 접속 정보의 값마다 Base64로 디코딩한 뒤 AES-128(ECB, PKCS5Padding)로 푼다.
4. `secrets/provided.properties`와 `secrets/sample-orders.xml`을 만든다. 샘플은 받은 바이트 그대로 저장한다.

| 응답 | 안쪽 항목 | 설정 |
| --- | --- | --- |
| `APPLICANT_KEY` (암호화 안 됨) | - | `applicant.key` |
| `ORDER_TB_CONN` | `URL`, `ID`, `PASSWORD` | `order.db.url`, `.user`, `.password` |
| `SHIPMENT_TB_CONN` | `URL`, `ID`, `PASSWORD` | `shipment.db.url`, `.user`, `.password` |
| `FTP_CONN` | `URL`, `PORT`, `ID`, `PASSWORD`, `PATH` | `ftp.host`, `.port`, `.user`, `.password`, `.directory` |
| `SAMPLE_DATA` (Base64만) | - | `secrets/sample-orders.xml` |

두 DB 응답에 있는 `TABLE`은 쓰지 않는다. 테이블 이름은 과제에 정해져 있다.

두 파일 중 하나라도 이미 있으면 API를 부르지 않고 멈춘다. 실패하면 이유만 알려 주고, 받은 값은 화면에 출력하지 않는다.

## 프로필

| 실행 | 읽는 파일 |
| --- | --- |
| 지정 안 함 또는 `--profile=local` | `config/local.properties` |
| `--profile=provided` | `secrets/provided.properties` |

- `local`에서는 DB 주소가 `jdbc:h2:file:` 또는 `jdbc:h2:mem:`으로 시작하고 FTP가 `localhost` 또는 `127.0.0.1`일 때만 시작한다. 실수로 제공 환경에 연결하는 것을 막는다. H2도 `tcp`나 `ssl` 주소는 다른 컴퓨터에 접속할 수 있어 거부한다.
- `provided`는 읽기 전용이 아니다. 켜자마자 스케줄러가 미전달 주문의 배송을 저장한다.
- 모르는 실행 옵션이 있으면 시작하지 않는다. 오타 때문에 의도와 다른 프로필로 실행되는 것을 막는다.
- 이력 파일은 프로필마다 나눈다. 로컬에서 보낸 샘플의 해시가 남아 제공 환경에서 409로 막히지 않게 하기 위해서다.
- 필수 항목이 없거나 숫자 항목이 1(`server.threads`는 3)보다 작으면 항목 이름만 알려 주고 시작하지 않는다. 값은 출력하지 않는다.

## 항목

| 항목 | 기본값 | 설명 |
| --- | --- | --- |
| `server.port` | `8080` | HTTP 포트. `127.0.0.1`에만 연다 |
| `server.threads` | `6` | HTTP 스레드 수. 3 이상. 두 개는 회계 요청과 이력 조회에 남기고, 주문은 나머지 수만큼만 함께 받는다 ([ADR-0018](adr/0018-limit-waiting-orders.md)) |
| `applicant.key` | 필수 | 지원자 키 |
| `applicant.name` | 필수 | 회계 파일명에 넣을 한글 이름 |
| `shipment.interval.seconds` | `300` | 배송 전달 주기 |
| `order.db.url`, `order.db.user`, `order.db.password` | 필수 | 주문 DB |
| `shipment.db.url`, `shipment.db.user`, `shipment.db.password` | 필수 | 운송 DB. 지금은 주문 DB와 값이 같아도 따로 적는다 |
| `ftp.host`, `ftp.port`, `ftp.user`, `ftp.password` | 필수 | 회계 FTP |
| `ftp.directory` | 필수 | 업로드 폴더 |
| `ftp.attempts` | `3` | 최대 업로드 시도 횟수 |
| `history.db.path` | `data/프로필/history` | 이력 DB 파일 |
| `timeout.connect.seconds` | `10` | DB와 FTP 접속 제한 시간. DB는 TCP 연결까지만 적용되고 로그인부터는 응답 제한 시간을 쓴다 |
| `timeout.response.seconds` | `30` | DB와 FTP 응답 제한 시간. 회계 파일을 보내다 멈췄는지도 이 간격으로 확인한다 |

FTP는 수동(passive) 모드, 바이너리 전송, UTF-8 파일명으로 쓴다. 로그인하면 `OPTS UTF8 ON`으로 UTF-8을 쓴다고 알린다. 알려 주지 않으면 한글 파일명을 다른 인코딩으로 읽는 서버가 있고, 깨진 이름으로 올라간 파일은 고칠 수 없기 때문이다. 이 명령을 모르는 서버가 거부하면 무시하고 계속한다.

## 로컬 환경

제공 환경 대신 H2와 테스트용 FTP를 쓴다. **주문 DB와 운송 DB는 서로 다른 H2 DB로 만든다.** 제공 환경은 둘이 같은 DB라서, DB가 나뉘어도 동작한다는 설계는 로컬에서만 증명할 수 있다. 테스트용 코드는 `src/test`에만 두고 제출용 JAR에 넣지 않는다.

| 명령 | 하는 일 |
| --- | --- |
| `./gradlew test` | 단위 테스트와 로컬 통합 테스트 |
| `./gradlew runLocal` | 테스트용 FTP를 띄우고, 테이블을 준비한 뒤 `local` 프로필로 실행. 요청은 `http://127.0.0.1:8080`에서 받는다 |
| `./gradlew build` | 실행할 수 있는 JAR 생성. 라이브러리를 포함한다 |

`runLocal`은 가짜 주문 XML도 `data/local/sample-orders.xml`에 만든다. 테스트용 FTP는 제어 포트와 수동 모드 데이터 포트를 루프백에 연다. 새 파일 업로드와 목록 조회를 지원하며, 올린 파일은 종료 시 사라진다.

시작하면 저장되어 있던 주문의 배송을 바로 전달하고, 이후 `shipment.interval.seconds`마다 전달한다. 새로 보낸 주문이 전달되는 것을 빨리 보려면 `config/local.properties`의 값을 줄이거나 프로그램을 다시 시작한다.

JAR로 실행하면 테이블을 만들지 않는다. `runLocal`을 한 번 실행한 뒤에 쓴다. 테이블이 없으면 배송 전달이 주기마다 `SAVE_SHIPMENT / FAIL`을 남긴다.

파일 DB 내용은 종료 후에도 남는다. 메모리 DB를 쓰려면 `jdbc:h2:mem:order;MODE=Oracle`처럼 URL에 이름을 지정한다. `runLocal`은 DB 연결을 실행 중에 유지하므로 애플리케이션이 접속을 끊었다 다시 열어도 테이블과 데이터가 남아 있다. 끝낼 때는 Ctrl+C를 누른다. 처리 중인 요청을 마친 뒤 DB와 FTP를 닫는다.

DB 주소의 `DB_CLOSE_ON_EXIT=FALSE`는 종료 신호를 받은 H2가 저장 중인 주문 DB를 먼저 닫지 않게 한다. `WRITE_DELAY=0`은 커밋한 내용을 바로 쓰게 한다. H2는 기본적으로 늦게 쓰고, DB의 마지막 연결이 닫힐 때 남은 내용을 쓴다. 그래서 이 설정을 빼면 연결을 계속 열어 두는 `runLocal`에서는 201로 응답한 주문도 직후에 강제로 끝낼 때 사라진다. 이력에는 저장이 끝난 것으로 남아 다시 보내도 409만 받는다. JAR는 요청마다 연결을 닫아 주문은 남지만, 전달하던 배송은 사라진다. Oracle은 커밋을 마치면 남으므로 생기지 않는 문제다.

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
