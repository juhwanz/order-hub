# order-hub

쇼핑몰 주문을 받아 **주문 DB, 회계 FTP, 운송 DB**로 전달하는 주문 연계(EAI) 프로그램이다. 프레임워크 없이 순수 Java 21로 만들었다.

가장 중요한 목표는 하나다. **중간에 실패해도 주문이 빠지거나 중복되지 않고, 어디서 멈췄는지 알 수 있어야 한다.**

> 주문 저장과 배송 전달 중 **6개 시점에서 강제로 종료해도**, 다시 켜면 주문, 배송, 회계 파일의 주문 번호가 **모두 일치했다.**

![쇼핑몰 주문이 order-hub를 거쳐 주문 DB, 회계 FTP, 운송 DB로 전달되고 모든 단계가 이력에 남는 구조](docs/images/overview.png)

## 검증 결과

| 확인한 것 | 결과 |
| --- | --- |
| 제공 환경 전체 실행 | 상품 70건 중 정상 63건이 **주문 63건, 배송 63건, 회계 파일 63건**으로 전달됨. 주문자가 없는 7건은 제외하고 이유를 이력에 남김 |
| 강제 종료 후 복구 | 본문을 받는 중, 받은 직후, 번호를 예약한 직후, 배송 10건, 25건, 40건을 전달한 뒤에 각각 강제 종료. 주문 누락과 중복 없음 ([테스트](src/test/java/eai/LocalScenarioTest.java)) |
| 자동 테스트 | 278개 모두 통과 (2026-12-26) |

자세한 내용은 [테스트 계획](docs/testing.md)과 [제공 환경 실행 결과](docs/provided-run.md#실행-결과)에 있다.

## 핵심 설계

| 문제 | 해결 | 결정 기록 |
| --- | --- | --- |
| 배송을 저장한 직후 프로그램이 죽으면? | 배송을 먼저 저장하고 주문 상태를 나중에 바꾼다. 배송 번호를 주문 번호와 같게 해 DB의 PK가 중복을 막는다 | [0003](docs/adr/0003-shipment-id-equals-order-id.md), [0004](docs/adr/0004-shipment-before-status.md) |
| 응답을 못 받아 같은 XML을 다시 보내면? | 저장하기 전에 주문 번호를 예약하고, 같은 XML에는 같은 번호를 쓴다 | [0014](docs/adr/0014-reserve-order-ids.md) |
| 잘못된 상품이 섞여 있으면? | 그 상품만 제외하고 정상 주문은 저장한다. 제외한 이유는 응답과 이력에 남긴다 | [0005](docs/adr/0005-exclude-invalid-items.md) |

첫 번째 문제는 이렇게 복구된다.

![배송 저장 직후 강제 종료되어도, 다시 실행하면 PK 중복으로 저장을 건너뛰고 상태만 바꿔 배송이 한 건만 남는 과정](docs/images/recovery.png)

이 과정은 이력에도 그대로 남는다. 로컬에서 `A001`의 배송을 저장한 직후 강제로 끝내고, 다시 켠 뒤 회계 파일까지 만든 다음 `GET /orders/A001/history`로 조회한 결과다. 주요 항목만 옮겼다.

| 시각 | 인터페이스 | 단계 | 결과 | 뜻 |
| --- | --- | --- | --- | --- |
| 16:40:11 | IF-01 | `SAVE_ORDER` | `SUCCESS` | 주문을 저장함 |
| | | | | *(배송 저장 직후 강제 종료, 다시 실행)* |
| 16:40:12 | IF-03 | `SAVE_SHIPMENT` | **`SKIP`** | 이미 저장된 배송이라 건너뜀 |
| 16:40:12 | IF-03 | `UPDATE_STATUS` | `SUCCESS` | 주문을 `SHIPPED`로 바꿈 |
| 16:40:17 | IF-02 | `UPLOAD_FTP` | `SUCCESS` | 회계 파일에 포함됨 |

## 구조

![flow는 인터페이스만 쓰고 adapter.out이 그 인터페이스를 구현하며, history와 transform을 함께 쓰는 코드 구조](docs/images/architecture.png)

세 흐름은 서로 호출하지 않는다. 운송 DB가 멈춰도 주문은 계속 받고, 밀린 배송은 다음 주기에 전달한다. 자세한 구조는 [아키텍처](docs/architecture.md)에 있다.

## 빠른 실행

JDK 21만 있으면 된다. 로컬 DB와 테스트용 FTP는 함께 준비된다.

```bash
./gradlew runLocal
```

다른 터미널에서 주문을 보내고, 회계 파일을 요청하고, 이력을 조회한다. 배송은 5분마다 자동으로 전달된다.

```bash
curl --data-binary @data/local/sample-orders.xml http://127.0.0.1:8080/orders
curl -X POST http://127.0.0.1:8080/accounting-files
curl http://127.0.0.1:8080/orders/A001/history
```

테스트는 `./gradlew test`로 실행한다. 단계별 설명, JAR 실행, Windows 명령은 [실행 방법](docs/running.md)에 있다.

## 가정

요구사항에 없어 직접 정한 내용이다.

- 주문 XML의 상품 1건을 주문 1건으로 저장하고, 주문 1건에 배송은 1건이다.
- 회계 파일은 요청 API를 호출했을 때 만들고, 그 시점의 주문 전체를 담는다.
- 배송은 프로그램을 시작할 때 한 번, 이후 5분마다 전달한다. 주기는 설정으로 바꿀 수 있다.
- 주문 상태는 `RECEIVED`(접수)와 `SHIPPED`(배송 전달) 두 가지다.

## 문서

| 알고 싶은 것 | 문서 |
| --- | --- |
| 무엇을 만들었나 | [요구사항](docs/requirements.md), [API 명세](docs/api.md) |
| 어떻게 만들었나 | [아키텍처](docs/architecture.md), [데이터 모델](docs/data-model.md), [상세 설계](docs/detailed-design.md) |
| 실패하면 어떻게 되나 | [인터페이스 처리 규칙](docs/interfaces.md), [장애별 동작](docs/interfaces.md#장애별-동작) |
| 왜 그렇게 정했나 | [결정 기록(ADR)](docs/adr/README.md) |
| 어떻게 실행하고 확인했나 | [실행 방법](docs/running.md), [설정과 실행 환경](docs/configuration.md), [테스트 계획](docs/testing.md), [제공 환경 실행](docs/provided-run.md) |
