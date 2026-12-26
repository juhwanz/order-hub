# 데이터 모델

```mermaid
erDiagram
    ORDER_TB ||--o| SHIPMENT_TB : "배송 전달"
    ORDER_TB |o--o{ INTERFACE_HISTORY : "처리 이력"

    ORDER_TB {
        VARCHAR2 ORDER_ID PK "주문 ID"
        VARCHAR2 APPLICANT_KEY PK "지원자 키"
        VARCHAR2 USER_ID "주문자 ID"
        VARCHAR2 ITEM_ID "상품 ID"
        VARCHAR2 NAME "주문자 이름"
        VARCHAR2 ADDRESS "주문자 주소"
        VARCHAR2 ITEM_NAME "상품명"
        VARCHAR2 PRICE "가격"
        VARCHAR2 STATUS "처리 상태"
        TIMESTAMP CREATE_TIME "생성 일시 (DB 자동 입력)"
    }

    SHIPMENT_TB {
        VARCHAR2 SHIPMENT_ID PK "배송 ID (= ORDER_ID)"
        VARCHAR2 APPLICANT_KEY PK "지원자 키"
        VARCHAR2 ORDER_ID "주문 ID (논리 참조)"
        VARCHAR2 ITEM_ID "상품 ID"
        VARCHAR2 ADDRESS "배송 주소"
        TIMESTAMP CREATE_DATE "생성 일시 (DB 자동 입력)"
    }

    INTERFACE_HISTORY {
        BIGINT HISTORY_ID PK "이력 ID"
        VARCHAR TX_ID "거래 ID"
        VARCHAR IF_ID "인터페이스 ID"
        VARCHAR ORDER_ID "주문 ID (논리 참조)"
        VARCHAR STEP "처리 단계"
        VARCHAR RESULT "결과"
        VARCHAR REF_VALUE "참고값"
        VARCHAR MESSAGE "실패 원인"
        TIMESTAMP CREATED_AT "처리 일시"
    }
```

- `ORDER_TB`와 `SHIPMENT_TB`는 제공된 테이블이다. 구조를 바꾸지 않는다. 문자열은 모두 `VARCHAR2(100)`이다.
- `INTERFACE_HISTORY`는 로컬 H2 파일 DB에 직접 만든다.
- 관계는 모두 논리 관계다. FK가 없으므로 애플리케이션이 정합성을 지킨다.
- `CREATE_TIME`과 `CREATE_DATE`는 `INSERT` 문에서 뺀다. `NULL`을 직접 넣으면 기본값이 적용되지 않는다.

## 주문 XML

EUC-KR로 인코딩되어 있고, XML 선언과 최상위 태그가 없다. 주문자(`HEADER`)와 상품(`ITEM`)이 따로 나열되며 `USER_ID`로 연결한다.

```xml
<HEADER>
    <USER_ID>USER01</USER_ID>
    <NAME>홍길동</NAME>
    <ADDRESS>서울특별시 강남구</ADDRESS>
</HEADER>
<ITEM>
    <USER_ID>USER01</USER_ID>
    <ITEM_ID>ITEM01</ITEM_ID>
    <ITEM_NAME>티셔츠</ITEM_NAME>
    <PRICE>20000</PRICE>
</ITEM>
```

## 매핑

상품 1건이 `ORDER_TB` 1행이 된다.

| `ORDER_TB` | 값 |
| --- | --- |
| `ORDER_ID` | 직접 생성 |
| `APPLICANT_KEY` | 설정에서 읽음 |
| `USER_ID`, `NAME`, `ADDRESS` | `HEADER` |
| `ITEM_ID`, `ITEM_NAME`, `PRICE` | `ITEM` |
| `STATUS` | `RECEIVED` |

| `SHIPMENT_TB` | 값 |
| --- | --- |
| `SHIPMENT_ID`, `ORDER_ID` | `ORDER_TB.ORDER_ID` |
| `APPLICANT_KEY`, `ITEM_ID`, `ADDRESS` | `ORDER_TB`의 같은 컬럼 |

`ORDER_ID`는 `A001`부터 `A999`, 다음은 `B001` 순서로 만들고 `Z999`까지 쓴다. 저장하기 전에 번호 범위를 이력에 예약하고, 마지막으로 예약한 번호의 다음부터 부여한다. 저장에 실패한 번호는 비어 있을 수 있다. 남은 번호가 부족하면 하나도 저장하지 않고 오류로 처리한다. ([ADR-0014](adr/0014-reserve-order-ids.md))

## `INTERFACE_HISTORY`

| 컬럼 | 타입 | 필수 | 설명 |
| --- | --- | --- | --- |
| `HISTORY_ID` | BIGINT | O | PK, 자동 증가 |
| `TX_ID` | VARCHAR(36) | O | 한 번의 실행을 묶는 UUID |
| `IF_ID` | VARCHAR(5) | O | `IF-01`, `IF-02`, `IF-03` |
| `ORDER_ID` | VARCHAR(100) | | 주문 ID. 요청이나 실행 전체에 대한 기록이면 비움 |
| `STEP` | VARCHAR(20) | O | 단계 이름 |
| `RESULT` | VARCHAR(10) | O | `SUCCESS`, `FAIL`, `SKIP`, `UNKNOWN`(결과를 알 수 없음) |
| `REF_VALUE` | VARCHAR(200) | | 본문 해시, 예약한 번호 범위(예: `A001~A063`), 파일명, 배송 ID, 제외된 상품의 `USER_ID/ITEM_ID`, 잘못된 주문자의 `USER_ID` |
| `MESSAGE` | VARCHAR(500) | | 실패 원인, 회계 파일의 크기. 개인정보는 넣지 않음 |
| `CREATED_AT` | TIMESTAMP | O | 처리 일시 |

인덱스: `(ORDER_ID, CREATED_AT)`, `(RESULT, CREATED_AT)`, `(REF_VALUE)`, `(TX_ID)`

| 인터페이스 | `STEP` 순서 |
| --- | --- |
| IF-01 | `RECEIVE` → `VALIDATE` → `RESERVE_ID` → `SAVE_ORDER` |
| IF-02 | `CREATE_FILE` → `UPLOAD_FTP`. 재시도하면 둘 다 새 파일명으로 다시 남는다 |
| IF-03 | `SAVE_SHIPMENT` → `UPDATE_STATUS` |
