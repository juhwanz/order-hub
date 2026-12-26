# order-hub

쇼핑몰 주문을 받아 주문 DB, 회계 FTP, 운송 DB로 전달하는 EAI 방식의 주문 연계 프로그램이다. 시스템끼리 직접 연결하지 않고 이 프로그램이 허브 역할을 한다. 프레임워크 없이 순수 Java로 만든다.

> 현재 상태: 주문 저장(IF-01), 회계 전달(IF-02), 배송 전달(IF-03), 이력 조회 API까지 구현하고, 로컬과 제공 환경에서 전체 실행을 확인했다. 진행 상황은 [docs/plan.md](docs/plan.md)에 있다.

## 하는 일

| 인터페이스 | 시작 조건 | 처리 |
| --- | --- | --- |
| IF-01 주문 저장 | `POST /orders` | 주문 XML → `ORDER_TB` |
| IF-02 회계 전달 | `POST /accounting-files` | `ORDER_TB` → CSV → FTP |
| IF-03 배송 전달 | 스케줄러 (기본 5분) | `ORDER_TB` → `SHIPMENT_TB` |

모든 단계의 결과를 이력으로 남겨, 어떤 주문이 어디까지 처리됐고 왜 실패했는지 조회할 수 있다.

## 핵심 설계

- **배송은 빠지지도 중복되지도 않는다.** 배송을 먼저 저장하고 `STATUS`를 나중에 바꾼다. 배송 ID를 주문 ID와 같게 해서 DB의 PK가 중복을 막는다.
- **맞지 않는 데이터가 정상 주문을 막지 않는다.** 주문자가 없는 상품만 제외하고, 이유를 응답과 이력에 남긴다.
- **같은 XML을 두 번 보내도 중복 저장되지 않는다.** 저장하기 전에 주문 번호를 예약하고 같은 XML에는 같은 번호를 쓴다. 저장 도중 끊겨도 다시 보내면 되고, 중복은 DB의 PK가 막는다.

결정과 이유는 [docs/adr](docs/adr/README.md)에 있다.

## 실행 방법

JDK 21이 필요하다. 명령은 모두 저장소 폴더에서 실행한다. macOS에서 여러 버전을 쓴다면 먼저 버전을 지정한다.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
```

```bash
./gradlew test                                   # 테스트
./gradlew build                                  # JAR 생성
./gradlew runLocal                               # 로컬 DB와 테스트용 FTP를 준비하고 실행. 끝낼 때는 Ctrl+C
```

Windows에서는 명령 프롬프트(cmd)에서 `./gradlew` 대신 `gradlew.bat`을 쓴다. 개발과 확인은 macOS에서 했다.

### 세 흐름을 차례로 확인하기

`runLocal`을 실행한 채 다른 터미널에서 진행한다. 배송을 5분 기다리지 않으려면 `runLocal`을 켜기 전에 `config/local.properties`의 `shipment.interval.seconds`를 `5`로 줄이고, 확인이 끝나면 되돌린다.

**1. 주문 저장(IF-01)**: 가짜 주문을 보낸다. 처음 보내면 201과 `savedCount` 63, 제외된 상품 7건이 나온다. 이 파일은 로컬에서만 쓴다. 제공 환경에는 보내지 않는다. `-d`는 줄바꿈을 없애므로 `--data-binary`를 쓴다.

```bash
curl --data-binary @data/local/sample-orders.xml http://127.0.0.1:8080/orders
```

**2. 배송 전달(IF-03)**: 요청하지 않아도 다음 배송 주기(기본 5분)에 운송 DB로 전달된다. 프로그램을 다시 시작하면 바로 전달된다.

**3. 회계 전달(IF-02)**: 회계 파일을 요청한다. 201과 파일명, 주문 건수가 나온다.

```bash
curl -X POST http://127.0.0.1:8080/accounting-files
```

**4. 이력 조회**: 위의 단계가 남았는지 주문별, 날짜별로 본다. 주문 번호는 1번 응답에 나온 것으로, 날짜는 보낸 날로 바꾼다.

```bash
curl http://127.0.0.1:8080/orders/A001/history
curl "http://127.0.0.1:8080/history?result=FAIL&date=2026-12-26"
```

### JAR로 실행할 때

```bash
java -Xmx512m -XX:+ExitOnOutOfMemoryError -jar build/libs/order-hub.jar
```

테이블이 있어야 하므로 `runLocal`을 먼저 한 번 실행했다가 끝낸다. 둘을 함께 켤 수는 없다. 회계 파일은 올릴 수 없다. 테스트용 FTP는 `runLocal`이 켜고, `runLocal`을 끝내면 올린 파일과 함께 사라진다. JAR만 켜고 회계 파일을 요청하면 502 `FTP_UPLOAD_FAILED`가 나온다. 주문 저장, 배송 전달, 이력 조회는 그대로 된다.

JAR의 두 옵션을 빼지 않는다. 메모리가 부족해진 프로그램이 어중간하게 살아 있지 않고 바로 끝나게 한다. 이유는 [상세 설계](docs/detailed-design.md#메모리)에 있다.

`--profile=provided`는 제공 환경에 연결할 때만 쓴다. 켜자마자 미전달 주문의 배송을 저장하므로 읽기 전용이 아니다. 접속 정보를 받아 복호화하는 도구와 설정 방법은 [설정과 실행 환경](docs/configuration.md)에 있다.

## 가정

요구사항에 없어 직접 정한 내용이다.

- 회계 파일은 별도 요청 API를 호출했을 때 만든다. 요청 시점의 주문 전체를 담는다.
- 배송은 프로그램을 시작할 때 한 번, 이후 5분마다 전달한다. 주기는 설정으로 바꿀 수 있다.
- 주문 상태는 `RECEIVED`(접수)와 `SHIPPED`(배송 전달) 두 가지다.
- 주문 XML의 상품 1건을 주문 1건으로 저장한다.
- 주문 1건에 배송은 1건이다.

## 문서

- [요구사항](docs/requirements.md)
- [아키텍처](docs/architecture.md)
- [데이터 모델](docs/data-model.md)
- [인터페이스 처리 규칙](docs/interfaces.md)
- [API 명세](docs/api.md)
- [상세 설계](docs/detailed-design.md)
- [설정과 실행 환경](docs/configuration.md)
- [테스트 계획](docs/testing.md)
- [결정 기록(ADR)](docs/adr/README.md)
