# API 명세

응답은 모두 JSON(UTF-8)이다. 단, `Host`가 없거나 `Content-Length`가 잘못된 것처럼 HTTP 형식부터 틀린 요청은 Java의 `HttpServer`가 직접 400이나 501과 짧은 HTML로 답한다. 이 요청은 처리하지 않는다. 배송 전달(IF-03)은 API가 없고 스케줄러로만 실행한다.

## `POST /orders`

주문 XML을 저장한다. 본문은 EUC-KR XML이다. 오류나 시간 초과로 결과를 모르면 **같은 XML을 그대로 다시 보낸다.** 같은 주문 번호로 이어서 처리하므로 중복되지 않는다. 저장이 끝난 XML을 일부러 새 주문으로 다시 등록하려면 `POST /orders?force=true`로 보낸다. `force`는 `true`나 `false`만 받고, 생략하면 `false`다.

`excluded`의 상품을 고쳐 다시 보낼 때는 **그 상품과 주문자 정보만 담아** 보낸다. 전체를 고쳐 다시 보내면 내용이 다른 XML이라 새 주문으로 보고, 이미 저장된 상품까지 중복된다.

`201 Created`

```json
{
  "txId": "거래 ID",
  "alreadySaved": false,
  "savedCount": 1,
  "orderIds": ["A001"],
  "excluded": [
    { "userId": "USER99", "itemId": "ITEM02", "reason": "주문자 정보가 없습니다." }
  ]
}
```

`alreadySaved`가 `true`면 이전 시도에서 이미 저장된 주문을 확인만 했고 **새로 저장하지 않았다.** `savedCount`와 `orderIds`는 그때 저장한 주문이다. `force=true`로 새 주문을 더 등록하려던 것이라면 한 번 더 `force=true`로 보낸다.

| 상태 | 코드 | 상황 |
| --- | --- | --- |
| 400 | `INVALID_XML` | XML을 읽을 수 없음 |
| 400 | `NO_VALID_ITEM` | 저장할 상품이 없음. 응답에 `excluded`도 넣는다 |
| 400 | `INVALID_PARAMETER` | `force` 값이 잘못됨 |
| 409 | `DUPLICATE_REQUEST` | 저장이 끝난 같은 XML. 주문이 DB에 있는 것까지 확인했다. 응답에 이전 거래 ID `previousTxId`, 기존 주문 번호 `orderIds`, 저장하지 않은 상품 `excluded`를 넣는다 |
| 413 | `BODY_TOO_LARGE` | 본문이 5MB를 넘음 |
| 500 | `ORDER_SAVE_FAILED` | DB 오류. 저장된 주문 없음. 같은 XML을 다시 보낸다 |
| 500 | `ORDER_ID_EXHAUSTED` | 남은 주문 번호가 부족함. 하나도 저장하지 않음 |
| 500 | `RESULT_UNKNOWN` | 이번이나 이전 시도에서 저장됐는지 알 수 없음. 메시지에 예약한 번호 범위를 넣는다. 같은 XML을 다시 보낸다 |
| 500 | `HISTORY_MISMATCH` | 이력과 `ORDER_TB`가 맞지 않아 저장하지 않음. 저장이 끝났다는 주문이 DB에 없는 경우도 포함. 사람이 확인한다 |
| 503 | `HISTORY_UNAVAILABLE` | 이전 요청을 확인하거나 시작 이력 또는 번호 예약을 남길 수 없어 처리하지 않음. 같은 XML을 다시 보낸다 |
| 503 | `ORDER_BUSY` | 먼저 온 주문이 밀려 있어 처리하지 않음. 잠시 뒤 같은 XML을 다시 보낸다 |

오류 응답에도 `excluded`, `previousTxId`, `orderIds`는 표에 적힌 경우에만 있다. `excluded`의 `userId`와 `itemId`는 알 수 없으면 `null`이다. 409의 `excluded`는 본문을 다시 검증한 결과다. 저장한 뒤 검증 코드가 바뀌어 본문을 읽을 수 없거나 상품 수가 달라졌으면 비워 두고, 메시지로 이력을 확인하라고 알린다. `force`를 두 번 적으면 `INVALID_PARAMETER`다.

**응답 없이 연결이 끊기는 경우**가 있다. 본문을 끝까지 받지 못했거나, 30초 안에 다 보내지 않았거나, 프로그램이 끝나는 중이거나, 앞선 요청이 밀려 30초 넘게 기다린 경우다. 이 요청은 처리하지 않지만 보낸 쪽은 처리된 뒤에 끊긴 것과 구분할 수 없으므로, 똑같이 같은 XML을 다시 보낸다.

## `POST /accounting-files`

회계 파일을 만들어 FTP에 올린다. 본문은 없다.

`201 Created`

```json
{
  "txId": "거래 ID",
  "fileName": "주문목록_홍길동_20261224_150000123.csv",
  "orderCount": 1
}
```

주문이 없으면 `200 OK`, `fileName`은 `null`, `orderCount`는 `0`이다.

| 상태 | 코드 | 상황 |
| --- | --- | --- |
| 409 | `ACCOUNTING_IN_PROGRESS` | 다른 회계 파일을 처리하는 중. 이 요청은 처리하지 않았으므로 끝난 뒤 다시 요청한다 |
| 500 | `ORDER_READ_FAILED` | DB 오류 |
| 502 | `FTP_UPLOAD_FAILED` | 3회 모두 업로드 실패, 또는 종료 요청을 받아 더 올리지 않음 |
| 502 | `FTP_RESULT_UNKNOWN` | 올라갔는지 확인할 수 없음. 메시지에 파일명을 넣는다 |

## `GET /orders/{orderId}/history`

주문 하나의 처리 단계를 시간 순서로 조회한다. 이력이 없으면 404 `HISTORY_NOT_FOUND`.

주문 번호가 적힌 기록만 나온다. 요청이나 실행 전체에 대한 기록은 번호가 없어 나오지 않는다. 회계 파일 업로드 실패, 저장 결과를 모르는 `SAVE_ORDER / UNKNOWN`, 운송 DB 접속 실패가 그렇다. 이런 기록은 아래의 날짜별 조회로 찾는다.

## `GET /history?result=FAIL&date=2026-12-24`

날짜별로 결과를 조회한다. `result`는 `SUCCESS`, `FAIL`, `SKIP`, `UNKNOWN` 중 하나다. 주문 ID가 없는 오류도 여기서 확인한다. 날짜는 한국 시간 기준이다. 두 조건은 모두 한 번씩 넣는다. 없거나, 잘못됐거나, 여러 번 넣으면 400 `INVALID_PARAMETER`. 맞는 이력이 없으면 200과 빈 `items`를 돌려준다.

두 이력 API의 응답 항목은 같다. 값이 없는 항목도 `null`로 넣는다. `createdAt`은 초 아래 자리가 있으면 함께 나온다.

```json
{
  "items": [
    {
      "txId": "거래 ID",
      "ifId": "IF-03",
      "orderId": "A001",
      "step": "SAVE_SHIPMENT",
      "result": "SUCCESS",
      "refValue": "A001",
      "message": null,
      "createdAt": "2026-12-24T15:05:00+09:00"
    }
  ]
}
```

## 공통 오류

| 상태 | 코드 | 상황 |
| --- | --- | --- |
| 404 | `NOT_FOUND` | 없는 주소 |
| 405 | `METHOD_NOT_ALLOWED` | 지원하지 않는 메서드 |
| 500 | `INTERNAL_ERROR` | 예상하지 못한 오류 |
| 503 | `HISTORY_UNAVAILABLE` | 이력 DB를 조회할 수 없음 |

## 오류 응답 형식

```json
{
  "txId": "거래 ID",
  "code": "INVALID_XML",
  "message": "XML을 읽을 수 없습니다."
}
```
