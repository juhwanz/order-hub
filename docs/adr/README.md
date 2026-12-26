# 결정 기록 (ADR)

| 번호 | 결정 | 상태 |
| --- | --- | --- |
| [0001](0001-plain-java.md) | 프레임워크 없이 순수 Java를 쓴다 | 승인 |
| [0002](0002-independent-flows.md) | 앱 하나에 독립된 흐름 3개를 둔다 | 승인 |
| [0003](0003-shipment-id-equals-order-id.md) | 배송 ID를 주문 ID와 같게 한다 | 승인 |
| [0004](0004-shipment-before-status.md) | 배송을 먼저 저장하고 상태를 나중에 바꾼다 | 승인 |
| [0005](0005-exclude-invalid-items.md) | 맞지 않는 상품만 제외한다 | 승인 |
| [0006](0006-block-resend-by-hash.md) | 같은 XML은 본문 해시로 막는다 | 대체됨 (ADR-0014) |
| [0007](0007-history-in-local-h2.md) | 처리 이력은 로컬 H2에 저장한다 | 승인 |
| [0008](0008-accounting-file-on-request.md) | 회계 파일은 요청 API로 만든다 | 승인 |
| [0009](0009-flush-history-to-disk.md) | 이력은 한 건마다 디스크에 쓴다 | 대체됨 (ADR-0015) |
| [0010](0010-single-process-by-history-lock.md) | 이력 DB 파일 잠금으로 중복 실행을 막는다 | 승인 |
| [0011](0011-local-environment-by-default.md) | 기본은 로컬 환경에서 실행하고 검증한다 | 승인 |
| [0012](0012-record-unknown-result.md) | 결과를 알 수 없으면 실패로 보지 않고 따로 남긴다 | 승인. 주문 저장 부분만 대체됨 (ADR-0014) |
| [0013](0013-fetch-settings-tool.md) | 접속 정보는 별도 도구로 한 번만 받는다 | 승인 |
| [0014](0014-reserve-order-ids.md) | 주문 번호를 먼저 예약하고 같은 XML에는 같은 번호를 쓴다 | 승인 |
| [0015](0015-write-history-together.md) | 함께 남길 이력은 모아서 디스크에 한 번 쓴다 | 승인 |
| [0016](0016-reject-doubtful-body.md) | 온전한지 의심스러운 본문은 전체를 거부한다 | 승인 |
| [0017](0017-reject-overlapping-accounting.md) | 처리 중에 온 회계 요청은 기다리게 하지 않고 거절한다 | 승인. 스레드 최솟값만 대체됨 (ADR-0018) |
| [0018](0018-limit-waiting-orders.md) | 기다리는 주문 요청의 수를 제한한다 | 승인 |
| [0019](0019-record-file-name-before-upload.md) | 회계 파일명을 올리기 전에 이력에 남긴다 | 승인 |
| [0020](0020-confirm-saved-orders-before-409.md) | 409로 답하기 전에 주문이 DB에 있는지 확인한다 | 승인 |

## 작성 규칙

- 파일명은 `번호-짧은-영문-제목.md`다.
- 상황, 결정, 고려한 다른 방법, 결과 순서로 쓴다.
- 승인된 ADR의 결정은 고치지 않는다. 바뀌면 새 ADR을 쓰고, 이전 것의 상태를 `대체됨 (ADR-번호)`로 바꾼다.
- 되돌리기 쉬운 작은 선택은 ADR로 쓰지 않는다.
