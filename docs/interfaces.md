# 인터페이스 처리 규칙

## IF-01 주문 저장

```mermaid
sequenceDiagram
    autonumber
    participant C as 쇼핑몰
    participant F as IF-01 주문 저장
    participant H as 이력 DB
    participant O as 주문 DB

    C->>F: POST /orders (XML)
    F->>H: 같은 본문 해시의 이전 요청 조회
    alt 이미 성공했거나 결과 불확실 (force=true가 아님)
        F->>H: RECEIVE / SKIP
        F-->>C: 409
    else 새 요청, 이전 요청이 모두 실패, 또는 force=true
        F->>F: XML 파싱
        F->>H: RECEIVE / SUCCESS (해시 포함)
        F->>F: USER_ID로 연결하고 검증
        F->>H: 제외된 상품마다 VALIDATE / FAIL
        F->>O: 마지막 ORDER_ID 조회
        F->>O: 정상 상품 전체 저장 후 커밋
        F->>H: 주문마다 SAVE_ORDER / SUCCESS
        F-->>C: 201 (주문 ID, 제외된 상품)
    end
```

1. 본문 바이트의 SHA-256 해시를 구하고 재전송인지 확인한다. 이력 DB를 조회할 수 없으면 503으로 응답한다. `force=true`면 409로 막지 않고 진행하지만, 나머지 규칙은 똑같이 적용한다.
2. 본문을 MS949(EUC-KR을 포함하는 확장 인코딩)로 읽어 임시 최상위 태그로 감싼 뒤 파싱한다. 값의 앞뒤 공백은 없앤다. 인코딩이 맞지 않는 바이트가 있거나, XML이 깨졌거나, 최상위에 `HEADER`와 `ITEM`이 아닌 태그가 있으면 해시와 함께 `RECEIVE / FAIL`을 남기고 400으로 응답한다.
3. `RECEIVE / SUCCESS`와 해시를 이력에 남긴다. **이 기록에 실패하면 저장하지 않고 503으로 응답한다.** 기록이 없으면 재전송을 막을 수 없기 때문이다.
4. `HEADER`를 모두 읽은 다음 `ITEM`을 `USER_ID`로 연결한다. 나온 순서로 연결하지 않는다.
5. 맞지 않는 데이터를 골라 이력에 남긴다.
6. 남은 상품에 `ORDER_ID`를 부여해 한 트랜잭션으로 저장한다. PK가 겹치면 롤백하고 번호를 다시 받아 최대 3회 시도하고, 모두 겹치면 저장 실패로 처리한다. `Z999`까지 남은 번호가 부족하면 하나도 저장하지 않는다.
7. 주문마다 `SAVE_ORDER / SUCCESS`를 남기고 응답한다.

한 프로세스 안에서 IF-01은 한 번에 하나씩 처리한다. 같은 XML이 동시에 들어와도 한 번만 저장하기 위해서다.

### 맞지 않는 데이터

| 상황 | 처리 | 이력 |
| --- | --- | --- |
| 주문자가 없는 상품 | 그 상품만 제외 | `VALIDATE / FAIL` |
| `ITEM`의 항목이 없거나, 비었거나, 두 번 나오거나, UTF-8 기준 100바이트를 넘음 | 그 상품만 제외 | `VALIDATE / FAIL` |
| `HEADER`의 항목이 위와 같이 잘못됨 | 그 주문자의 상품 모두 제외 | `VALIDATE / FAIL` |
| `PRICE`가 0 이상의 정수가 아님 | 그 상품만 제외 | `VALIDATE / FAIL` |
| 같은 `USER_ID`의 `HEADER`가 내용이 다르게 여러 개 | 그 주문자의 상품 모두 제외 | `VALIDATE / FAIL` |
| 같은 `USER_ID`의 `HEADER`가 내용까지 같음 | 하나로 봄 | 남기지 않음 |
| 같은 주문자와 상품이 여러 번 나옴 | 각각 다른 주문으로 저장 | 남기지 않음 |
| 상품이 없는 주문자 | 저장할 주문 없음 | `VALIDATE / SKIP` |
| 저장할 상품이 하나도 없음 | 400 | `SAVE_ORDER / FAIL` |

길이는 UTF-8 바이트로 검사한다. 제공 DB의 `VARCHAR2(100)`이 100바이트인지 100글자인지와 관계없이 저장할 수 있는 가장 엄격한 기준이다.

### 재전송

같은 해시의 **모든** 이전 요청을 보고 정한다. 가장 최근 것만 보면, 성공한 뒤 `force=true` 재등록이 실패했을 때 다음 재전송이 통과해 중복된다.

| 이전 요청의 결과 | 처리 |
| --- | --- |
| 없음 | 받는다 |
| 전부 `RECEIVE / FAIL` 또는 요청 전체의 `SAVE_ORDER / FAIL` | 다시 받는다 |
| 하나라도 성공 | 409 |
| 하나라도 `UNKNOWN`이거나 시작 기록만 있고 결과 없음 | 409. 저장됐는지 확인한 뒤 `force=true`로 다시 보낸다 |

409로 막은 요청은 `RECEIVE / SKIP`으로 남기고, 위 판단에서는 제외한다.

`VALIDATE / FAIL`은 상품 하나에 대한 기록이므로 요청의 실패로 보지 않는다.

커밋 도중 연결이 끊기면 저장 여부를 알 수 없다. 이때는 `FAIL`이 아니라 `SAVE_ORDER / UNKNOWN`을 남기고 `RESULT_UNKNOWN`으로 응답한다. 이력의 참고값과 응답 메시지에 저장하려던 번호 범위(예: `A001~A063`)를 넣는다.

결과가 불확실한 요청은 이렇게 확인한다. 한 트랜잭션이므로 전부 있거나 전부 없다.

- 번호 범위가 남아 있으면 `ORDER_TB`에서 내 지원자 키와 그 번호를 조회한다.
- 프로그램이 죽어 번호 범위도 없으면 `RECEIVE` 이력의 시각 이후에 생긴 내 주문을 `CREATE_TIME`으로 조회한다.
- 주문이 있으면 다시 보내지 않는다. 없으면 `force=true`로 다시 보낸다.

## IF-02 회계 전달

```mermaid
sequenceDiagram
    autonumber
    participant C as 요청자
    participant F as IF-02 회계 전달
    participant O as 주문 DB
    participant T as 회계 FTP
    participant H as 이력 DB

    C->>F: POST /accounting-files
    F->>O: 내 주문 전체 조회
    F->>F: CSV 생성
    F->>H: CREATE_FILE / SUCCESS
    loop 실패가 확실할 때만 재시도, 최대 3회
        F->>T: 새 파일명으로 업로드
        F->>T: 목록에서 파일명과 크기 확인
        F->>H: UPLOAD_FTP / 결과와 파일명
    end
    alt 업로드 성공
        F->>H: 주문마다 UPLOAD_FTP / SUCCESS
        F-->>C: 201 (파일명, 주문 건수)
    else 3회 모두 실패했거나 결과를 알 수 없음
        F-->>C: 502
    end
```

1. 내 주문 전체를 `ORDER_ID` 순서로 조회한다. 없으면 `CREATE_FILE / SKIP`을 남기고 파일 없이 200으로 응답한다. 조회에 실패하면 `CREATE_FILE / FAIL`을 남기고 500으로 응답한다.
2. CSV를 만든다.
3. FTP에 올린다. 전송을 시작한 뒤에는 오류가 나도 바로 재시도하지 않고, 목록에서 파일명과 크기를 확인해 결과를 정한다. 연결이 끊겼으면 새로 연결해 확인한다.

   | 상황 | 판단 | 다음 행동 |
   | --- | --- | --- |
   | 전송을 시작하기 전에 실패 (접속, 로그인, 폴더 이동) | `FAIL` | 올라간 파일이 없으므로 재시도 |
   | 파일이 있고 크기가 같음 | `SUCCESS` | 끝. 업로드 응답만 못 받은 경우도 포함 |
   | 파일이 없거나 크기가 다름 | `FAIL` | 새 파일명으로 재시도 |
   | 목록을 조회할 수 없음 | `UNKNOWN` | **재시도하지 않고** 502로 응답 |

4. 재시도 전에 1초 기다리고, 재시도를 포함해 최대 3회 시도한다. 올라간 파일은 지우거나 덮어쓸 수 없으므로 결과를 모르는 채 다시 올리지 않는다.
5. 시도마다 파일명과 결과를 `UPLOAD_FTP`로 한 줄 남긴다. 최종 성공하면 파일에 포함된 주문마다 `UPLOAD_FTP / SUCCESS`를 남긴다.

실패한 시도의 잘린 파일이 FTP에 남을 수 있고 지울 방법이 없다. 회계팀은 API 응답이나 이력에서 성공으로 확인된 파일만 써야 한다.

| 항목 | 규격 |
| --- | --- |
| 파일명 | `주문목록_이름_yyyyMMdd_HHmmssSSS.csv`. 한글은 완성형(NFC)으로 통일한다. macOS에서 온 이름은 자모가 분리된 형태일 수 있어 목록에서 찾지 못할 수 있다 |
| 인코딩 | UTF-8 (BOM 포함) |
| 컬럼 | `ORDER_ID`, `USER_ID`, `NAME`, `ITEM_ID`, `ITEM_NAME`, `PRICE`, `CREATE_TIME` |
| 날짜 형식 | `yyyy-MM-dd HH:mm:ss` (한국 시간) |
| 형식 | 첫 줄은 컬럼명. 쉼표, 따옴표, 줄바꿈이 있는 값은 따옴표로 감쌈 |

## IF-03 배송 전달

```mermaid
sequenceDiagram
    autonumber
    participant S as 스케줄러
    participant F as IF-03 배송 전달
    participant O as 주문 DB
    participant D as 운송 DB
    participant H as 이력 DB

    S->>F: 실행 (기본 5분)
    F->>O: STATUS가 RECEIVED인 내 주문 조회
    O-->>F: 미전달 주문 목록
    loop 주문마다
        F->>D: SHIPMENT_TB 저장 (SHIPMENT_ID = ORDER_ID)
        alt 저장 성공
            F->>D: 커밋
            F->>H: SAVE_SHIPMENT / SUCCESS
        else PK 중복이고 내용도 같음 (이미 저장된 배송)
            F->>H: SAVE_SHIPMENT / SKIP
        end
        F->>O: STATUS를 SHIPPED로 변경 후 커밋
        F->>H: UPDATE_STATUS / SUCCESS
        opt 처리 중 오류 (내용이 다른 PK 중복 포함)
            F->>H: 실패 단계 / FAIL과 원인
            Note over F: 롤백하고 STATUS를 유지한 채 다음 주문으로 진행
        end
    end
```

- 프로그램을 시작하면 바로 한 번 실행하고, 이후에는 **앞 실행이 끝난 때부터** 설정한 주기만큼 기다렸다가 실행한다(`scheduleWithFixedDelay`). 실행이 겹치지 않는다.
- `STATUS`는 `RECEIVED`일 때만 바꾼다. 바뀐 행이 없으면 다른 실행이 먼저 처리한 것이므로 `UPDATE_STATUS / SKIP`으로 남긴다.
- PK 중복이면 저장된 행의 `ORDER_ID`, `ITEM_ID`, `ADDRESS`를 모두 비교한다. 전부 같으면 `SKIP`, 하나라도 다르면 `FAIL`로 남기고 `STATUS`를 바꾸지 않는다. 이력에는 다른 컬럼의 이름만 적는다.
- 커밋 결과를 알 수 없으면 그 단계를 `UNKNOWN`으로 남기고 이번 실행을 끝낸다. 배송 저장이었다면 다음 실행에서 PK로 확인된다. `STATUS` 변경이었다면, 바뀌지 않은 주문만 다음 실행의 대상이 된다.
- 실행마다 DB별로 연결을 하나씩 열어 쓰고 닫는다.
- DB 접속 자체가 안 되거나 도중에 끊기면 이번 실행을 끝내고 이력에 한 번만 남긴다.

| 멈춘 시점 | 남은 상태 | 다음 실행 |
| --- | --- | --- |
| 배송 커밋 전 | 배송 없음, `RECEIVED` | 처음부터 다시 처리 |
| 배송 커밋 직후 응답을 못 받음 | 배송 있음, `RECEIVED` | PK 중복으로 알아차리고 `STATUS`만 변경 |
| 배송 커밋 후, `STATUS` 변경 전 | 배송 있음, `RECEIVED` | 저장을 건너뛰고 `STATUS`만 변경 |
| `STATUS` 커밋 후, 이력 저장 전 | 배송 있음, `SHIPPED` | 처리 대상이 아님. 마지막 이력만 빠짐 |

## 시간 제한과 종료

- DB와 FTP의 접속, 응답 대기에 모두 시간 제한을 둔다. 기본값은 접속 10초, 응답 30초다. 제한이 없으면 응답 없는 DB 하나 때문에 배송 스케줄러가 영원히 멈출 수 있다.
- 시간 초과로 결과를 알 수 없을 때는 다음 실행의 PK 중복 확인으로 맞춘다.
- 정상 종료 요청을 받으면 새 작업을 받지 않고, 처리 중인 작업을 최대 30초 기다린 뒤 끝낸다.
- 날짜와 시간은 실행하는 컴퓨터 설정과 관계없이 `Asia/Seoul`로 처리한다.

## 이력 저장이 실패했을 때

IF-01의 시작 기록(3번)을 빼고는 본 업무를 계속하고 로그 파일에 남긴다. 최종 상태는 `ORDER_TB.STATUS`로 판단한다.
