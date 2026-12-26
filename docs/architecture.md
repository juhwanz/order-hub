# 아키텍처

애플리케이션 하나 안에 독립된 연계 흐름 3개를 둔다. 시스템끼리 직접 연결하지 않고 모든 데이터가 이 프로그램을 거친다.

```mermaid
flowchart LR
    MALL["쇼핑몰"]
    REQ["회계 파일 요청자"]
    OPS["운영 담당자"]

    subgraph APP["연계 애플리케이션 (순수 Java, 단일 JAR)"]
        direction LR
        subgraph IN["adapter.in"]
            HTTP["HTTP 핸들러"]
            SCH["배송 스케줄러"]
        end
        subgraph FLOW["flow"]
            F1["IF-01 주문 저장"]
            F2["IF-02 회계 전달"]
            F3["IF-03 배송 전달"]
        end
        TR["transform<br/>XML·CSV·배송 변환"]
        HIS["history<br/>이력 기록·조회"]
        subgraph OUT["adapter.out"]
            OR["주문 DB 어댑터"]
            FT["FTP 어댑터"]
            SR["운송 DB 어댑터"]
        end
    end

    ODB[("주문 DB<br/>ORDER_TB")]
    FTP["회계 FTP"]
    SDB[("운송 DB<br/>SHIPMENT_TB")]
    HDB[("이력 DB (H2)<br/>INTERFACE_HISTORY")]

    MALL -->|"주문 XML"| HTTP
    REQ -->|"파일 생성 요청"| HTTP
    OPS -->|"이력 조회"| HTTP
    HTTP --> F1
    HTTP --> F2
    HTTP --> HIS
    SCH --> F3
    F1 --> OR
    F2 --> OR
    F2 --> FT
    F3 --> OR
    F3 --> SR
    FLOW -.->|"변환"| TR
    FLOW -.->|"단계별 기록"| HIS
    OR --> ODB
    FT -->|"CSV"| FTP
    SR --> SDB
    HIS --> HDB
```

## 패키지

![flow는 인터페이스만 쓰고 adapter.out이 그 인터페이스를 구현하며, history와 transform을 함께 쓰는 코드 구조](images/architecture.png)

| 패키지 | 역할 | EAI 개념 |
| --- | --- | --- |
| `eai.adapter.in` | HTTP 요청 수신, 스케줄 실행 | 수신 어댑터 |
| `eai.adapter.out` | 주문 DB, 운송 DB, FTP 접속 | 송신 어댑터 |
| `eai.transform` | XML → 주문, 주문 → CSV, 주문 → 배송 변환과 검증 | 데이터 변환 |
| `eai.flow` | 처리 순서, 재시도, 외부 접속용 인터페이스 정의 | 흐름 제어 |
| `eai.history` | 단계별 결과 기록과 조회 | 모니터링 |
| `eai.model` | 주문, 배송 데이터 | - |
| `eai.config` | 프로필, 접속 정보, 주기 설정 | - |
| `eai.setup` | 접속 정보 받기 도구. 주문 처리와 따로 한 번만 실행하며, 다른 패키지가 쓰지 않는다 | - |

의존 방향: `adapter.out`이 `flow`의 인터페이스를 구현한다. `flow`는 `adapter`를 모른다. 객체는 `main`에서 만들어 연결한다.

## 기술

| 용도 | 사용 |
| --- | --- |
| 언어, 빌드 | Java 21, Gradle |
| HTTP | JDK `HttpServer` |
| 주기 실행 | `ScheduledExecutorService` |
| DB | JDBC, Oracle 드라이버 |
| 이력 DB, 로컬 테스트 DB | H2 |
| FTP | Apache Commons Net (내부에서 쓰는 Commons IO가 함께 들어온다) |
| JSON | Jackson |
| 테스트 | JUnit 5, 테스트용 FTP 서버 (MockFtpServer) |

## 실행 프로필

| 프로필 | 연결 대상 | 실행하는 사람 |
| --- | --- | --- |
| `local` (기본) | 로컬 H2, 테스트용 FTP | 누구나 |
| `provided` | 제공 DB, 제공 FTP | 사용자만 |

프로필을 지정하지 않으면 항상 `local`이다. `provided`는 실행할 때 명시해야 하고, 접속 정보는 `secrets/` 폴더의 파일에서만 읽는다.

## 원칙

- **흐름끼리 직접 호출하지 않는다.** 운송 DB가 멈춰도 주문은 계속 받는다. `STATUS`로 미전달 주문을 찾는다.
- **트랜잭션은 직접 관리한다.** `setAutoCommit(false)`, `commit`, `rollback`을 쓴다.
- **주문 DB와 운송 DB는 각각 커밋한다.** 지금은 같은 DB지만 나뉘어도 동작해야 한다. ([ADR-0004](adr/0004-shipment-before-status.md))
- **HTTP 요청은 스레드 풀로 처리한다.** `HttpServer`의 기본 설정은 요청을 하나씩 처리한다. 크기를 고정해 동시에 여는 DB 연결 수도 함께 제한한다. 이 규모에서는 가상 스레드로 얻는 이점이 없다.
- **스케줄 작업은 예외를 밖으로 내보내지 않는다.** 예외가 나가면 이후 실행이 모두 취소된다.
- **서버는 `127.0.0.1`에만 연다.** 인증이 없는 과제용 프로그램이기 때문이다.
- **XML 파서는 외부 엔티티와 DOCTYPE을 막는다.**
