# 제공 환경 실행

제공 DB와 FTP에 넣은 데이터는 지울 수 없다. 그래서 점검을 마친 뒤 **사용자만** 직접 실행한다.

## 연결 전 점검

- [x] [테스트 계획](testing.md)의 1~3단계를 모두 통과했다
- [x] 내 지원자 키의 주문과 배송이 0건이다 (조회만. 2026-12-26 조회는 키를 잘못 넣었을 수 있어, 아래 실행 결과로 다시 확인했다)
- [x] 회계 파일명에 내 한글 이름이 들어간다 (설정값, 2026-12-26 사용자 확인)
- [x] 배송 주기와 접속 정보 설정이 맞다 (2026-12-26 사용자 확인)
- [x] 실제 샘플의 기대 저장 건수를 로컬에서 확인했다

## 실행 순서

**쓰기를 시작하기로 정하기 전에는 `--profile=provided`로 실행하지 않는다.** 읽기 전용이 아니다. 켜자마자 스케줄러가 돌아, 내 지원자 키로 `RECEIVED`인 주문이 있으면 배송을 저장하고 `STATUS`를 바꾼다.

**보낼 파일을 확인한다.** 이름이 같은 파일이 두 개 있고 저장 건수도 63건으로 같아, 잘못 보내도 건수로는 알 수 없다.

| 파일 | 내용 | 제공 환경에 |
| --- | --- | --- |
| `secrets/sample-orders.xml` | 실제 샘플 | **이것만 보낸다** |
| `data/local/sample-orders.xml` | 가짜 샘플 (`docs/running.md`의 예시 명령이 쓰는 파일) | 절대 보내지 않는다 |

1. 프로그램을 켜지 않고 DB 도구에서 `SELECT`로만 접속, 문자 집합, 내 주문과 배송 건수를 확인한다. 전에 넣은 데이터도 보이도록 **날짜 조건을 넣지 않는다.** 0건이 아니면 켜지 않는다.

   ```sql
   SELECT COUNT(*) FROM ORDER_TB WHERE APPLICANT_KEY = '내 키';
   SELECT COUNT(*) FROM SHIPMENT_TB WHERE APPLICANT_KEY = '내 키';
   ```

2. 로컬에서 켜 둔 프로그램을 끝내고, 저장소 폴더에서 제공 환경으로 실행한다. 로그에 `프로필: provided`가 나오는지 본다.

   ```bash
   java -Xmx512m -XX:+ExitOnOutOfMemoryError -jar build/libs/order-hub.jar --profile=provided
   ```

3. 다른 터미널에서 실제 샘플을 **한 번** 보낸다. 시험용 데이터는 지울 수 없으므로 따로 넣지 않는다. 201과 `savedCount` 63, `A001`~`A063`이 나와야 한다. 응답을 못 받았거나 `RESULT_UNKNOWN`이면 같은 명령을 그대로 다시 실행한다. `force=true`는 붙이지 않는다.

   ```bash
   curl --data-binary @secrets/sample-orders.xml http://127.0.0.1:8080/orders
   ```

4. 배송이 전달된 것을 확인한 뒤(기본 주기 5분) 회계 파일을 한 번 요청한다. 201과 `orderCount` 63이 나와야 한다.

   ```bash
   curl -X POST http://127.0.0.1:8080/accounting-files
   ```

5. 1번의 조회를 다시 해 주문과 배송이 63건씩인지 보고, FTP 파일을 확인한다. `CREATE_TIME`과 `CREATE_DATE`가 채워졌는지는 날짜 조건을 넣어 본다.

   ```sql
   SELECT COUNT(*) FROM ORDER_TB
   WHERE APPLICANT_KEY = '내 키' AND CREATE_TIME >= TRUNC(SYSDATE);

   SELECT COUNT(*) FROM SHIPMENT_TB
   WHERE APPLICANT_KEY = '내 키' AND CREATE_DATE >= TRUNC(SYSDATE);
   ```

시연 때 같은 샘플을 다시 보내면 409가 나온다. 시연용으로 내용이 다른 작은 XML을 미리 준비한다.

## 실행 결과

2026-12-26에 사용자가 직접 실행했다. 실제 샘플을 한 번 보내고 회계 파일을 한 번 요청했다.

- [x] 주문: 201, 저장 63건(`A001`~`A063`), 제외 7건
- [x] 배송: 다음 주기에 대상 63건, 전달 63건. 약 4.2초 걸렸다
- [x] 회계 파일: 201, 주문 63건, 4,255바이트. 첫 시도에 올라갔다
- [x] 이력에 `UNKNOWN`이 없고, `FAIL`은 제외된 상품 7건뿐이다. 로그에 경고가 없다
- [x] DB 도구로 조회해 주문과 배송이 63건씩이고, 한글이 깨지지 않았고, 모두 `SHIPPED`이며, `CREATE_TIME`과 `CREATE_DATE`가 채워졌다
- [x] FTP 목록에서 한글 파일명과 크기를 확인했다

전에 넣은 데이터가 없었다는 것도 확인됐다. 내 키의 주문이 있었다면 `HISTORY_MISMATCH`로 멈췄을 텐데 `A001`부터 저장됐고, 배송도 63건 모두 `SKIP` 없이 새로 저장됐다.
