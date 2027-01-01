# Relay 운영과 검증

## 코드로 원래 폰 로그인

`POST /device/pairings/{pairingId}/refresh`는 현재 공기계의 등록 비밀을 Bearer로 받는다. 중계 서버는 이전 코드·QR·대기 중인 확인 문구를 무효화하고 새 5분 초대를 같은 기기에 발급한다. 응답을 놓쳐 같은 요청을 재전송하면 같은 초대를 반환한다. 발급과 갱신은 IP당 분당 5회를 공유한다. `expiresAt`은 UTC 만료 시각이고 `expiresInMs`는 응답 시점의 남은 시간이다. 컨트롤러는 기기 시계 차이와 무관하게 서버가 확인한 상태를 사용한다.

Android 컨트롤러는 브라우저 없이 `POST /controller/pairings/native/start`로 6자리 코드 또는 QR 티켓과 S256 챌린지를 보낸다. 공기계의 명시적 확인 전 `POST /controller/pairings/native/finish`는 202를 돌려준다. 같은 핸들과 비밀 검증값을 제시해야 해당 공기계 권한을 받는다. 화면이 보이는 동안만 10초 간격으로 확인하며, 핸들당 분당 12회가 상한이다.

관리자 웹은 `/web/login`, Custom GPT와 선택적인 기존 Relay 계정 로그인은 `/oauth/authorize`를 사용한다. `POST /oauth/pair`로 유효한 코드 또는 QR 티켓을 제출하면 해당 흐름에만 확인 문구를 묶는다. `GET /oauth/pair/status`는 공기계가 자신의 페어링 비밀로 승인한 뒤에만 일회용 코드를 반환한다. 브라우저는 확인 화면이 보일 때만 10초마다 상태를 읽는다. 잘못된 코드, 중복 요청과 다른 기기의 접근은 제한된다. 기기마다 별도 소유자 범위를 사용한다. 같은 공기계의 추가 코드는 기존 기기 자격과 현재 등록을 확인해 같은 범위를 재사용한다. 운영자 키와 등록된 Identity 로그인도 지원한다.

## 브라우저에서 자체 배포

README의 배포 버튼은 `relay-server`를 독립 저장소로 복사한다. 이 폴더 안에 잠금 파일, Worker 자산, SQLite 클래스와 첫 마이그레이션이 들어 있다. 배포 창의 `SETUP_CODE`는 대시보드에서 보관하는 Secret이다. 첫 설정 때만 소유권 증명으로 입력한다. 이후에도 서명 키의 암호화와 관리자 비밀번호 검증에 사용하므로 이 값을 유지한다. 처음 방문하는 사람이 사이트 주소만으로 관리자를 선점할 수 없도록 한다.

`GET /health`는 Relay와 초기 설정 상태만 반환한다. 최초 `GET /`은 `/setup`으로 이동한다. 최초 설정을 하나의 Registry에서 직렬화하고 비밀번호에 소금과 PBKDF2를 적용한다. 임의 생성한 서명 키는 AES-GCM으로 암호화해 SQLite에 저장한다. 이후 `GET /setup`과 `POST /setup`은 재시작해도 403이다. 기존 운영자 키로 구성한 배포에서도 재설정을 막는다. 관리자 인증은 Secure/HttpOnly 세션 쿠키를 사용한다.

관리자 웹의 `POST /web/worker-invites`는 내 주소와 5분짜리 등록권이 든 QR을 생성한다. 비밀 부분은 URL 해시에 들어가며 QR은 이 Relay에서 직접 그린다. 공기계가 `POST /device/register`로 등록하면 다른 공기계의 재사용은 410이다. 응답이 소실되었을 때에는 동일한 공기계 검증값으로 재시도할 수 있다. 웹에서 여러 기기를 운영할 때 추가로 연결한 코드 기반 컨트롤러에는 지정한 한 대만 보인다.

로컬 개발자는 `relay-server`에서 `npm ci`, `npm test`를 실행할 수 있다. 기존 `RELAY_SIGNING_KEY`·`OWNER_SETUP_KEY` 구성도 지원한다. 배포 전체 사용량 지표에는 선택적으로 `USAGE_ADMIN_KEY`를 설정한다. ChatGPT Custom Action을 추가할 때에는 Cloudflare 대시보드의 **Settings → Variables and Secrets**에 `GPT_CLIENT_ID`, `GPT_CLIENT_SECRET`를 설정하고 같은 자격을 GPT 편집기에 넣는다.

`/setup/gpt` 페이지에서 소유자가 GPT 편집기에 표시된 콜백 URL을 등록한다. 최초 콜백은 `GPT_REDIRECT_URI` 환경값으로도 설정할 수 있다. HTTPS 주소의 호스트와 GPT 경로를 검증하고 등록된 정확한 URL만 허용한다. `/openapi.yaml`은 요청받은 배포 도메인에 맞춰 스펙을 반환한다.

선택적으로 `OPENAI_IDENTITY_CLIENT_ID`와 해당하는 `OPENAI_IDENTITY_CLIENT_SECRET`을 설정한다. 등록할 웹 콜백은 `https://<relay>/oauth/callback`이다. 이 등록이 있어야 Relay의 로그인 페이지에 ChatGPT Identity가 표시된다. 공기계 자체의 플랜 모델 로그인은 별도의 공식 로컬 플로우다. [OpenAI 로그인 방식](https://developers.openai.com/siwc/quickstart)

로컬 수동 개발 시에는 위 설정을 `.dev.vars`에 넣을 수 있다. `npm test`에는 계정·인터넷 배포·모델 키가 필요 없다. 의존성은 최초 `npm ci`에서 내려받는다.

## 인증과 전달

1. 공기계의 `POST /device/pairings` 응답에는 5분짜리 6자리 코드·QR 티켓과 Worker 전용 등록 비밀이 있다. 원래 폰이 `POST /controller/pairings/claim`으로 요청한 뒤 **공기계에서 같은 확인 문구를 대조하고 승인**해야 기기 토큰을 얻는다. 계정·IP 단위 속도 제한을 적용한다.
2. 원래 폰과 Custom GPT는 `/oauth/authorize`와 `/oauth/token`을 사용한다. 기존 계정으로 로그인할 때에는 네이티브 클라이언트도 시스템 브라우저와 PKCE를 사용한다. 인증 코드는 90초, 한 번만 유효하고 OAuth 갱신 토큰은 교체한다. 기기 토큰과 Controller 토큰은 용도가 다르다.
3. 공기계는 `/v1/worker/socket`, 원래 폰의 알림 서비스는 `/v1/controller/socket`으로 아웃바운드 WSS를 연다. 소유자마다 하나의 SQLite Object를 두고 기기별 태그로 소켓을 찾는다. 접속 시 발급 세대를 확인하고, 페어링 해제 시 기존 소켓과 기기 세대를 무효화한다. 재연결 시 세션 정보는 소켓 attachment와 SQLite에서 복원한다.
4. HTTP `createCommand`는 온라인인 유휴 기기에만 작업을 접수한다. `(소유자, requestId)`가 같고 기기와 본문이 같으면 기존 작업 ID를 돌려준다. 이 보장은 작업의 24시간 보존 기간까지다. 기기별 활성 작업은 하나다. 일반 작업 기한은 15분이며, 베타 23에서 협상한 재사용 공기계 직접 제어 작업의 기한은 null이다.
5. Worker는 순번이 있는 `REPORT`로 진행·질문·승인·완료를 보낸다. Relay는 SQL에 반영한 뒤 `ACK`를 보낸다. 재전송으로 동작별 승인이 추가되지 않는다. 승인 대기 중에는 Worker 보고만으로 `DONE`이나 `RUNNING`으로 건너뛸 수 없다. 원래 폰은 상태 WSS 또는 `getCommand`로 결과를 받는다.
6. 승인은 소유자·기기·작업·단계·화면 ID·동작 해시·유효기한으로 범위를 한정한다. 금액·대상 등 화면 내용이 바뀌면 Worker가 실행 직전 재관찰에서 막는다. 연결이 끊긴 사이 실제 터치가 일어났는지 확정할 수 없으면 `OUTCOME_UNKNOWN`으로 끝내고 사람이 결과를 확인한다.

## 무료 플랜에서 관리하는 값

| 항목 | Cloudflare 무료 플랜 기준 | 이 구현의 처리 |
| --- | --- | --- |
| Workers HTTP 요청 | 100,000/일 | 웹 화면이 보이고 작업이 진행 중일 때만 주기적으로 조회한다. |
| Durable Objects 요청 | 100,000/일 | 일반 명령은 소유자 Object 하나에서 처리한다. 수신 WebSocket 데이터 메시지의 과금 환산은 20:1이다. |
| Durable Objects 실행 시간 | 13,000 GB-s/일 | `acceptWebSocket`와 휴면 이벤트 핸들러를 사용한다. 일반 `server.accept()`, 상시 타이머를 사용하지 않는다. |
| SQLite 데이터 | 읽기 500만 행/일, 쓰기 10만 행/일, 계정 합계 5GB | 작업당 최근 전이 48건만 보관한다. 프레임은 24 KiB까지, 알람 1회에 최대 64개 작업을 처리한다. |

Workers 한도와 Durable Objects 한도는 별도다. 계정에 배포된 다른 앱의 사용량도 영향을 준다. 실제 과금·할당량은 Cloudflare 대시보드에서 확인한다. [Workers 한도](https://developers.cloudflare.com/workers/platform/limits/) · [DO 무료 한도와 과금 방식](https://developers.cloudflare.com/durable-objects/platform/pricing/)

**연결 유지.** 정적 텍스트 `ping`에는 `setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"))`가 응답한다. 앱 핸들러나 SQLite를 거치지 않는다. Android는 120초 간격 WebSocket 프로토콜 ping을 사용한다. 별도의 텍스트 heartbeat를 동시에 보내지 않는다. 재연결은 2초부터 최대 5분까지 지수 백오프와 지터를 사용하고, 안정적으로 60초 연결된 뒤에만 실패 횟수를 초기화한다. [Cloudflare 휴면 API](https://developers.cloudflare.com/durable-objects/best-practices/websockets/)

**조회.** 웹 대시보드는 화면이 보이고 작업이 `RUNNING` 또는 `PENDING_APPROVAL`일 때 2.5초 간격으로 조회한다. 대기 중이거나 탭을 숨기면 주기적인 조회를 멈추고, 탭으로 돌아오면 상태를 한 번 갱신한다. 브라우저 에이전트용 `/delegate` 페이지에서는 작업 상태를 수동으로 갱신한다. 429 응답에서는 `Retry-After`를 따른다.

**보존.** SQLite에는 목표, 제한된 진행 요약·질문·승인 자료·결과와 전이 기록만 저장한다. 원본 이미지, UI 트리, 임의 JSON 필드는 거절한다. `due` 인덱스와 `alarm()`이 기한이 지난 활성 작업을 `EXPIRED`로 바꾼다. 종료·만료 시각에서 24시간이 지난 행을 삭제하면서 이력과 요청 중복 방지 기록도 함께 정리한다. 다음 정리 시각이 있으면 알람 하나를 예약한다. 활성 기기 등록 자체는 사용자가 페어링을 해제할 때까지 유지한다. [DO 알람](https://developers.cloudflare.com/durable-objects/api/alarms/)

## UTC 일일 카운터

원래 폰에서 **오늘 사용량 조회**를 누르거나 Controller Bearer로 `GET /v1/usage`를 호출한다. 전체 Relay 합계는 관리용 Bearer로 `GET /admin/usage`를 호출한다. `nextCursor`가 있으면 `?after=<cursor>`로 다음 페이지를 읽어 같은 `day`의 각 페이지 값을 더한다.

| 필드 | 무엇을 세는가 |
| --- | --- |
| `daily_requests` | 계측 대상 HTTP 요청과 WebSocket 업그레이드. 내부 Object 호출, 정적 안내·스펙, 사용량 조회는 제외한다. |
| `daily_sqlite_writes` | 처리 중 SQL 커서가 보고한 `rowsWritten`, 알람 설정, 카운터 행 저장. 조회 요청도 계측 행 쓰기 1회를 발생시킨다. |
| `daily_gpt_calls` | 공기계가 ChatGPT 플랜·OpenAI Responses 호출 직전에 요청하고 Relay가 수락한 고유 `callId` 수. 같은 ID의 재전송은 한 번이다. Gemini, Custom GPT 자체 대화, 모델 토큰 수는 포함하지 않는다. 예약 직후 공기계 종료가 발생하면 실제 제공자 호출과 차이가 날 수 있다. |
| `websocket_messages`, `alarm_invocations` | 앱의 WebSocket 메시지 핸들러에 도달한 프레임과 알람 실행 횟수. 통신·과금 진단 시 함께 본다. |

날짜 경계는 UTC 00:00, 한국시간 09:00이다. 각 Object는 날짜와 카운터 행 하나를 유지한다. 새 날짜의 첫 조회부터 0으로 보이고 첫 이벤트에서 새 날짜 값이 저장된다. 자정에 모든 Object를 깨우는 cron이 필요 없다. 이 카운터는 앱이 관측한 사용량이다. Cloudflare 대시보드 수치에는 계정의 다른 서비스, 내부 RPC, 플랫폼 과금 환산 등이 반영된다.

## 재현

`npm test`가 실제 `wrangler dev --local` 프로세스를 띄운다. 테스트용 Object에 한해 종료 시각을 24시간 전으로 이동시킨 뒤 실제 알람의 삭제를 기다린다. 상태 확인에는 업무용 GET 대신 SQL 행을 직접 읽는 테스트 경로를 써서 조회 시 정리가 알람 시험을 대신하지 않도록 했다. 20회 ping 전후 동일한 카운터, 두 소유자의 격리, 중복 GPT 예약, 승인 전 완료 거절, UTC 날짜 경계도 검증한다. 로컬 런타임만으로 Cloudflare 운영 환경의 실제 청구 Duration을 측정할 수는 없다.

## 웹 세션과 공용 상태

승인 기한은 발행 후 최대 180초다. 만료 후 처음 도착한 승인에는 HTTP 410을 반환한다. 알람은 만료된 승인 카드를 제거하고 연결된 공기계로 취소 프레임을 보낸다. 웹은 RUNNING·PENDING_APPROVAL에서 업데이트가 2.5초간 없을 때 한 작업을 보완 조회한다. 그 외에는 푸시와 수동 갱신을 사용하고, 보이는 동안 대시보드를 최대 5분 간격으로 갱신한다. 브라우저가 숨겨지면 HTTP 조회와 소켓을 멈추며 복귀 때 한 번 갱신한다.

정적 웹 인터페이스, manifest, Apple touch icon과 서비스 워커를 Cloudflare Worker의 assets에서 서빙한다. `/web/login`은 고정 콜백과 PKCE로 동작하고 서버는 Secure·HttpOnly 세션 쿠키를 발급한다. 상태 변경과 쿠키로 인증하는 WebSocket은 브라우저의 Origin을 확인한다. 앱 셸만 오프라인 캐시에 저장한다.

`GET /status`는 Controller 소유자 범위이고 Android Worker는 기기 Bearer와 `X-Pocket-Role: worker`로 자신의 기기만 조회한다. `hibernating`은 마지막 업무 이벤트 이후 60초 이상 유휴인 열린 연결이다. 카운터와 다음 UTC 자정은 SQLite 날짜 슬롯에서 계산한다. 현재 요청 자체의 쓰기는 처리 종료 시 반영된다. 인증 요청·다른 프로젝트·정적 assets 등 계정 전체 사용량은 이 소유자 수치와 다를 수 있다. [응답 예시와 화면 계약](../docs/controller-design.ko.md)


## 기기 코드와 웹 직접 제어

`POST /web/pair`는 같은 출처의 폼에서 `digits`, QR의 선택적 `ticket`, `language`를 받는다. 현재 브라우저에 다른 기기 쿠키가 있어도 입력한 기기의 새 PKCE 흐름을 시작한다. 두 화면의 문구 확인이 끝나면 `/web/callback`에서 해당 기기에만 유효한 HttpOnly 쿠키를 발급하고 `/control`로 이동한다. 이 쿠키로 일반 작업 생성, 승인, 다른 기기 조회, 링크 발급은 할 수 없다.

`GET /v1/direct-sessions`는 연결된 기기를 반환한다. `POST /v1/direct-sessions`에는 `deviceId`, `requestId`, `language`를 보낸다. 온라인 기기 한 대라면 웹이 세션을 자동으로 열거나 이어간다. 같은 경로 아래 `/{id}`는 현재 화면, `/{id}/actions`와 `/{id}/cancel`은 조작과 중지에 사용한다. 남아 있던 동일 경로의 답변·승인 대기 작업은 먼저 중지하고 공기계의 중지 응답 뒤에 새 화면을 연다. 이미 제어한 다른 사용자의 세션에는 들어갈 수 없다. 외부 페이지는 직접 제어 링크로만 인증한다. 개인 컨트롤러에 승인 카드를 발송하지 않으며, 일반 게시 버튼은 공기계에서 곧바로 누른다. 결제·인증 등 보호 대상에서는 실행을 멈춘다.

## 기존 명령 API와 외부 AI 연결

소유자가 **AI 연결 링크 복사**를 누르면 동일 출처의 관리자 세션에서 `POST /delegates/link`로 기기 한 대와 `controlScope: "phone"`, `operator: true`를 전달한다. 같은 기기의 기존 공기계 링크는 소유자가 정상 연결할 때 같은 URL로 전환된다. 단일 앱 공유는 `directApp`과 `reviewer`를 전달한다. 베타 12 공기계는 `X-Pocket-Operator: 1`을 선언한다. 해당 연결의 `COMMAND.operator`는 `true`다. Android가 현재 노드에서 확인한 일반 앱 동작은 직접 실행한다. 보호된 승인과 인증 질문은 소유자에게 전달한다. `operatorMayAnswer`가 표시된 중단 질문만 해당 에이전트 연결에서 답할 수 있다. 최초 요청은 201, 같은 범위의 재요청은 200과 동일한 무기한 연결 정보를 반환한다. 기존 연결을 지정하는 `linkId`가 더 이상 유효하지 않으면 410을 반환한다. 링크의 인증 정보는 URL 프래그먼트로만 전달된다. 공유 해제 또는 공기계 페어링 해제 후에는 해당 링크로 접근할 수 없다. 기간제 키트는 `POST /delegates`에서 `duration`으로 지정한다. 공기계가 인증된 WebSocket에서 `X-Pocket-Direct: 1`을 선언하면 단일 앱을 조작할 수 있다. 베타 11부터 공기계는 `X-Pocket-Phone-Control: 1`도 선언한다. 개인 컨트롤러 명령은 기본적으로 해당 기기에 연결한 브라우저 에이전트에 보낸다. `/delegate`의 `TASK_GOAL`에 원래 목표를 표시한다. `executor: "pickle"`은 기존 API에서 사용하는 값으로 브라우저 에이전트(Meta Muse, ChatGPT의 dot, 피클 등)의 조작자 연결이 필요하고 `executor: "worker"`는 공기계 모델을 쓴다. 공기계 모델 명령에는 호환 기기에서 `COMMAND.appSelection: "automatic"`을 붙인다. 명령 전용 Delegate는 요청에 지정된 앱 범위를 유지한다. 에이전트가 공기계를 직접 조작하는 작업은 `COMMAND.controlScope`가 `phone`이며 화면마다 `OPEN_APP`(설치 이름 `name`)과 앱 안에서 `HOME`을 추가 지원한다. 사용 가능한 앱 화면은 `currentApp`, 앱 선택 화면은 `apps`(최대 24개 이름)를 반환한다.

`RUNNING` 보고의 `directTurn`에는 일회용 화면 ID, 버튼·입력칸 목록, 짧은 화면 문구와 앱이 열려 있는지가 들어간다. 서버는 보관 중인 화면을 해당 Delegate의 현재 작업에만 반환한다. `POST /jobs/{id}/actions`에 `{"turnId":"…","action":{"type":"CLICK","nodeId":"r.2"}}`를 보내면 서버가 최신 화면과 대상을 대조하고 공기계로 한 번만 전송한다. 같은 화면과 같은 동작의 재전송은 접수 확인만 반환한다. 다른 동작이나 오래된 화면은 409다. 작업 취소·종료·연결 단절·최대 180초의 화면 기한이 지나면 서버가 화면 목록을 지운다. 이미 선택한 화면은 즉시 지우며 입력 문자열 자체는 SQLite에 기록하지 않는다.

베타 16부터 Android 13 이상의 공기계가 제목만 노출하는 글쓰기 화면을 확인하면 `directTurn.bodyInput: true`를 보낼 수 있다. 이때 공기계 직접 조작 세션에서 `{"type":"TYPE_BODY","text":"본문"}`을 선택할 수 있다. 공기계는 현재 앱과 글쓰기 화면을 다시 확인하고 제목과 구분되는 본문 키보드 연결에서 한 번만 입력한다. 서버는 해당 화면에서 제공하지 않은 본문 요청을 거절한다.

베타 17 중계 서버는 공기계 조작자 명령에 `supportsBodyRetry: true`를 보낸다. 공기계가 본문을 보내기 전에 멈추면 다음 화면에 직전 `TYPE_BODY`의 `retryBodyTurnId`를 붙일 수 있다. 서버는 같은 작업의 실제 직전 본문 동작과 대조한다. 브라우저는 일치하는 화면에서만 같은 탭 메모리에 남은 문구를 입력칸에 복원한다. 재전송은 새 입력 요청이 있어야 한다.

공기계는 조작 직전 최신 대상과 창을 다시 확인한다. 평범한 화면 변경은 외부 AI에 다음 화면으로 돌아온다. 공기계 전체 조작자에게 들어온 기존 `/jobs`·`/v1/commands` 요청도 같은 직접 제어 세션을 사용한다. 공기계 모델이나 명시적으로 설정한 한 앱 조작자의 기존 명령 연동에는 작업별 승인 담당자와 만료 검사를 적용한다. `reviewer`가 `delegate`이면 외부 AI가 자신이 시작한 작업의 승인과 질문에 응답한다. 실시간 영상 소켓은 개인 컨트롤러에서 사용한다. 직접 조작은 별도 모델 호출 없이 기존 기기당 동시 작업 1개, 스텝·시간·요청 한도를 사용한다.

### On-demand pointer input

Beta 18 negotiates `supportsPointer` for a paired phone operator. A running direct turn with `pointer: true` accepts `POST /v1/direct-sessions/{id}/preview` with its `turnId`. The response contains a short-lived `previewId` and a JPEG of the visible app region. Pixels pass through memory during this request. Each device permits one outstanding preview for up to 7.5 seconds.

The controller sends `POINTER_TAP` with `previewId`, `x` and `y`. Coordinates from 0 to 9999 cover the displayed full-screen image. On beta 24 the phone dispatches one Android touch at that point, including surfaces absent from the advertised controls. It checks the foreground app and window, display rotation, bounds, protected targets and visibility. Layout landmarks and a coarse on-device image comparison tolerate animation. A different destination, covering window or expired receipt requires a fresh picture. Each picture is scoped to its originating turn and expires after 90 seconds. Selected-position typing (`TYPE_BODY` or `TYPE_AT_POINT`) separately verifies the intended editor. The Relay forwards the image transiently.

In beta 32 a rejected preview amount, a failed live amount check or an expired picture leaves the direct session in `RUNNING` while its budget remains. Read the next `directTurn` and its `display_status` on the same command. Select another control or request a fresh picture. Never replay the old `previewId`. The phone checks matching reward text locally and may reread changed artwork once before a final frame comparison. Protected actions and private screens can still end the session.

From beta 33, `GET /v1/direct-sessions/{commandId}` includes `action_turn_id` after an action is accepted. It identifies the last submitted turn. While `action_pending` is true, the current status says the phone is checking the action. A previous rejection remains in history. HTTP 202 acknowledges receipt only. Wait for the phone report and a new `directTurn` before sending another action. A repeated submission of the same action for the last turn returns the original receipt without sending a second touch. A submitted preview cannot be reused in a new turn.

From beta 34, a failed capture can return a `POINTER_FRAME` with `blocked` set to `SECURE_WINDOW` (protected capture) or `SECURITY_WARNING` (failed capture with a warning detected on the phone). This frame omits the image and warning text. An unrelated capture failure still returns `PREVIEW_UNAVAILABLE`.

For a matching request the relay returns HTTP 409 with `{"code":"PREVIEW_PROTECTED","reason":"SECURE_WINDOW"}` or the corresponding warning reason. It clears the picture receipt, replaces the current controls and text with empty arrays, and sets `directTurn.captureBlocked` to the reason. Keep the session in `RUNNING`. Only `REFRESH` and `DONE` actions are accepted for that turn. The session can also be stopped. While a picture request is in flight, attempts to operate the phone receive `PREVIEW_BUSY`. A new picture invalidates previous positions. Map taps to the decoded image, ignoring any surrounding padding.

From beta 35, a rejected `POINTER_TAP` marked `PREVIEW/PROTECTED` consumes the preview without sending a touch. The next available turn stays in `RUNNING` on the same command while its step budget remains. Choose another target. A live protection check or a protected screen can still halt the session.

From beta 36, this rule also covers a named `CLICK` on the bottom payment tab. A failed direct `OPEN_APP` foreground check offers a fresh turn under the same command ID with a retry hint in `display_status`. Wait for the new `turnId` before acting. The phone does not replay either action. Unconfirmed touch submissions can still return `OUTCOME_UNKNOWN`.

On the authenticated worker socket, the optional `X-Pocket-Version` header supplies a display-only `worker_version` in direct session device lists and job reads. It expires with the socket. Clients should accept its absence on older versions and offline devices.

When the foreground app changes during capture the phone may reply with `POINTER_FRAME` and `appChanged: true` without an image. The relay retires the previous turn and preview receipt and returns HTTP 409 `PREVIEW_APP_CHANGED`. Wait for the phone to report a new turn with its current app. The web controller follows one switch for the requested picture, without replaying input or transferring selected positions.

When `supportsBodyInspection` is offered, the worker can report `inspectBodyTurnId` for the preceding in-flight body submission if Android could not confirm the insertion. The relay sets `check_last_action` and offers a new screen in the same session. The controller clears the submitted text. This turn cannot also carry `retryBodyTurnId`.

### Direct session reconnection

A worker advertising `X-Pocket-Resume: 1` can resume an authenticated direct session within the original job deadline, or until manual stop for a persistent session. The relay drops the old turn and picture receipt on disconnect, keeps the job ID, and sends `RESUME_DIRECT` with the original scope, sequence and step. A fresh turn replacing an unconsumed turn at the same step carries `replacesTurnId`. The browser can restore an unsent draft for the same job and app; the operator must choose a new picture position. A worker observes a new screen before accepting a new action. Submitted actions are never replayed. If delivery or execution was interrupted, `check_last_action` tells the operator to inspect the result first. `reconnecting` and `device_connection` are available from the direct session read endpoint. The owner can stop the session or revoke the link while the phone is offline.

Beta 23 advertises `X-Pocket-Persistent: 1` and `X-Pocket-Editor: 1`. A reusable whole-phone operator session on a compatible worker has `persistentDirect: true`, `deadline: null` and `directTurn.expiresAt: null`. It has no step cap. SQLite stores a zero due time for an active session without a timer. Stopped jobs retain the usual 24-hour cleanup. The web controller remembers the session in the current tab. A fresh preview receipt is required for each new turn, and an interrupted action is never resent.

Beta 31 advertises `X-Pocket-Direct-Steps: 50` on the worker socket. The relay records `stepLimit: 50` when creating a time-limited direct job on a compatible phone. The command, resume frame and controller use the same budget. A missing limit means 20 for finite jobs. Persistent direct sessions remain uncapped. The finite report sequence budget allows three reports per step plus four for setup and termination.

When a turn offers `pointText: true`, `TYPE_AT_POINT` accepts a current `previewId`, normalized `x` and `y`, and up to 2000 characters of text. When a turn offers `enterKey: true`, `{"type":"ENTER"}` invokes the focused editor’s Go, Search, Done or Next action, or inserts Enter in an ordinary multiline editor. Both capabilities are restricted to a paired whole-phone operator and rechecked on the phone.

### Cursor text editing (fork beta 37)

A paired whole-phone operator turn that also offers `bodyInput: true` may carry `editText: true`. The controller can then send `{"type":"DELETE_CHARS","count":N}` (1–200) to delete N characters immediately before the caret of the post body editor, or `{"type":"REPLACE_TEXT","find":"old","replace":"new"}` (find 1–200 characters, replace up to 2000 and may be empty) to replace the phrase that sits immediately before the caret. The phone rechecks the writing screen and the keyboard connection for the body editor, then verifies the edit through `getSurroundingText` before reporting the result. No gesture is sent, so an input-method window over the body does not block the edit. Nothing is changed when the phrase is not right before the caret (`edit_not_found`) or the editor does not confirm the result (`body_unverified`). The relay stores neither the find nor the replace text and treats an interrupted edit like other body input (`check_last_action`).

### Fork beta 42: one-tap updater and edit_not_found

`GET /app-release` returns the fork's latest GitHub Release for the Android updater: `{versionName, versionCode, tag, apkUrl, size, sha256, publishedAt, notes}`. The relay reads the release list from GitHub and the `release.json` asset published with each build, caches the result for five minutes, and falls back to the tag when the manifest is missing. The phone downloads only `apkUrl` under `https://github.com/shpark3552/pocket-worker/releases/download/`, checks size and SHA-256, and hands the file to Android's package installer through its FileProvider. Android still shows its own update confirmation.

`POST /v1/update-notify` with `{"deviceId":"…"}` (controller scope `commands.write`) sends `{"type":"UPDATE_NOTIFY"}` over that device's worker socket. The phone then reads `/app-release` again, downloads the APK in the background and posts an install notification.

In a direct session, a `SELECT_TEXT`, `MOVE_CURSOR` or `REPLACE_TEXT` action whose phrase is not in the paragraph at the cursor (`edit_not_found`) no longer ends the session. Nothing was changed: the phone stays in `RUNNING`, reports the next turn with a hint in `display_status`, and the operator can tap the right paragraph and retry.

### Fork beta 43: action watchdog and ten-minute direct turns

A direct-control action that has not finished on the phone within 25 seconds no longer leaves the session waiting on `확인 중`. If a tap or gesture was already sent, the phone ends the session safely as `OUTCOME_UNKNOWN` and never retries it. Otherwise (nothing was typed or tapped) the phone stays in `RUNNING`, reports the next turn with a hint in `display_status`, and reads the current screen again. The built-in waits stay shorter (gesture 4 s, screenshot 5 s, text check 2.2 s), so the watchdog only fires on a genuinely stuck action.

A screen turn of a direct session (`directSession: true`) now stays valid for 10 minutes (`directTurn.expiresAt` = now + 600 000 ms, still capped by the session deadline) instead of 3 minutes, and the phone waits the same 10 minutes for the operator's next action. Ordinary non-direct jobs keep the 3-minute turn. The control page shows the remaining turn time (`남은 시간 N분`) and refreshes it every 15 seconds while a turn is open. Session lifetime (60 minutes), the 200-step budget and the 12-second stop grace are unchanged.

The tablet worker service also checks `GET /app-release` in the background: right after connecting, after each job, and every six hours (the app throttles repeated checks itself), so the update banner and notification appear without opening the app screen.

The `/app-release` lookup tries the GitHub REST API first and falls back to the repository's releases atom feed (`https://github.com/shpark3552/pocket-worker/releases.atom`) when the API is unavailable or rate limited (unauthenticated API calls share the Workers egress IP allowance). From the newest tag in the feed it reads the release's `release.json` asset directly, so the answer has the same shape either way.

### Fork beta 44: unlimited direct sessions, webview clicks and multi-line selections

A personal direct session opened from the owner's `/control` page on a worker that advertises `X-Pocket-Persistent: 1` is created with `deadline: null` (no 60-minute cap and no step cap, `stepLimit` is not sent). It ends only when the owner stops it (`POST …/cancel` → `CANCEL_REQUESTED` → `CANCELLED`) or presses 완료: the command frame carries `persistentDirect: true` and `finishOnDone: true`, so the phone's `DONE` report ends the job. `directTurn.expiresAt` is `null` and the control page shows `시간 제한 없음 · 수동 종료` instead of a remaining time. Workers without persistent sessions keep the hour-long session. The step budget a worker advertises with `X-Pocket-Direct-Steps` is now `2000` (the relay still accepts 50, 200 and 2000 for a finite direct job). While an unlimited session waits for the phone to reconnect (`recovery`), reopening `/control` replaces that idle session with a new one instead of `409 DEVICE_BUSY`.

`SELECT_TEXT` accepts up to 2000 characters and line breaks (`SELECT_TEXT_LIMIT`), so one selection can span several paragraphs. A new action `{"type":"SELECT_RANGE","from":"…","to":"…"}` (each ≤ 200 characters, same `editText: true` offer and phone-operator scope) selects from the start of `from` to the end of `to` across paragraphs.

On the phone, a `CLICK` whose target sits inside a WebView node is sent as a touch at the node's visible point (bounded by the 4-second gesture result timeout) instead of `ACTION_CLICK`, which can stay unanswered while the WebView loads the next page — the NAVER app's Npay 전체메뉴 link hang. Any other node click runs on a worker thread with a 6-second limit; when it does not answer the phone reports `RUNNING` with a fresh screen and the hint `direct_action_unanswered` (nothing is retried automatically). The 25-second action watchdog is unchanged.

The one allowed delete: in the Naver Blog app (`com.nhn.android.blog`) on a screen that lists temporary drafts (임시 저장 / 작성중) and without a payment word, `선택 삭제` and the confirmation button (`삭제` / `확인` of the delete prompt) are treated as an ordinary action. Every other `삭제`/`결제`/`송금`/`이체`/`구매`/`주문`/`등록`/`발행` label stays guarded as before.

When the worker socket drops, the phone cancels the running engine but stops waiting for a stuck action after 1.5 seconds, so the reconnect loop is no longer held until a blocked framework call returns; sockets the relay closes on purpose (1008, 4001) reconnect within about a second with a fresh token. The control page keeps polling a session that reports `reconnecting`, including personal `/control` pages.

### Fork beta 45: bounded accessibility IPC, raw-tree draft check, remote diagnostic log

Every accessibility call the phone makes into the app (`rootInActiveWindow`, `windows`, `getChild`, `refresh`, `performAction`, `findFocus`, `performGlobalAction`, `dispatchGesture`, the keyboard connection's `getSurroundingText` / `setSelection` / `sendText`) now runs on the phone's dedicated background IPC pool with a hard timeout, instead of the main thread. `observe()` itself is one such call with a 4-second hard limit; inside it the walk stops at its own budget (3 seconds, or 1.8 seconds from the moment a WebView node is reached) and returns the partial snapshot it collected so far with `truncated: true` and `timedOut: true` in the observation body. A busy WebView page (NAVER Npay 전체메뉴) therefore yields a partial screen the loop can report instead of a frozen session.

`SELECT_RANGE` / `SELECT_TEXT` phrases are matched with line breaks folded (`\n`, `\r\n` and U+2028 all match), the occurrence closest to the caret wins, and the whole selection runs on the IPC pool with a 4-second limit. A phrase that is missing, reversed, refused by the editor or timed out never ends the session: the next turn carries the hint `direct_edit_range_failed` with the reason code `edit_range_failed:<reason>` (for example `from_not_found`, `to_before_from`, `selection_not_applied`, `select_exception:IllegalStateException`, `timeout_4000`). A disconnect while a selection-only action (`SELECT_TEXT`, `SELECT_RANGE`, `MOVE_CURSOR`) is in flight no longer marks the last action as doubtful (`check_last_action`), because those actions do not change the document.

The draft-cleanup allowance (`선택 삭제` 및 삭제 확인의 `삭제`/`확인`) is decided from the labels of the raw tree walk (all windows of the app, up to 4000 labels) instead of the node summary that cuts off at 320 nodes, in both the observation and the preview layout. A pointer tap inside a non-interactive layout container that has no clickable ancestor is no longer blocked by that container's aggregated description (the NAVER Npay 전체메뉴 `View [0,51][2560,1392]` case); clickable controls, their text children, input fields and password fields keep their guards unchanged.

The phone keeps a ring of its last 50 diagnostic records (`{"event": …}` entries with event names, durations, node counts, reason codes and exception class names; no typed text, passwords or card numbers, digits in long runs are masked) and sends them over its device socket as `{"type":"DIAG_LOG","entries":[…]}` once after connecting and then when a new record was added. The relay stores the newest entries per device (`devices.diag`, `devices.diag_at`) and serves them to the owner only: `GET /v1/diag-log?deviceId=…` (scope `commands.read`; unauthenticated → 401) returns `{deviceId, displayName, updatedAt, limit: 50, entries}`, and `GET /status` adds `diag_updated_at` per device plus a `diagnostics` object with the last 10 entries for the focused device.

### Fork beta 46: guards relaxed to the minimum safety line, web content taps, wider control list

Owner request 2026-12-30: most of the old tap/click guards blocked ordinary work, so they are removed. The guard now keeps only a final money-out control (결제/송금/이체/출금/구매하기/바로구매/주문하기/주문확정, English Pay/payment/checkout/place order/buy now/purchase/transfer/withdraw), an account or permanent delete (탈퇴/회원 탈퇴/계정 삭제/영구 삭제/전체 삭제), a price-only button (just `15,000원`), and the Naver Blog FINAL 발행/등록/게시 when the publish settings panel or a publish confirmation prompt is open (the top 발행 button that opens the panel stays usable). Ordinary words — 확인/예약/적용/완료/저장/선택/변경/수정/삭제/동의/허용/승인/포인트 사용/본인 인증 — no longer block by themselves. The owner-confirmation switch no longer turns every 확인 into a prompt: a 확인/제출/신청 is prompted only when its dialog subtree carries a final payment/delete/publish confirmation prompt. OFFER/READOUT risks, anonymous amount rows for benefit lists, and INCOMPLETE guards from truncated trees are gone. Screen-wide guarded-context blocks for typing/CLICK/POINTER_TAP are removed; the target control itself is checked. Sensitive-screen detection (password/OTP input, clickable captcha controls) still applies, but article text that merely mentions 비밀번호/인증 no longer makes the screen unreadable.

Chrome desktop pages and in-app WebViews do not turn the aggregated page text (a large TextView/View with article text such as 예약/확인/3,280원) into a protected tap zone; plain non-clickable text with no clickable ancestor is never an action, in a browser page or a native app. Buttons, links, radio controls, input fields and password fields keep their own guards. The same page block no longer reports body-covered for TYPE_AT_POINT. In the Naver Blog app the 확인 of the category chooser and tag editor dialog is allowed.

A direct turn may carry up to 96 controls (`MAX_DIRECT_CONTROLS`, previously 32); the phone keeps collecting clickable and editable controls after the 320-node text summary is full (up to 180 extra nodes) and orders fields, overlay-window controls and publish/draft labels first.

`SELECT_RANGE` falls back to `ACTION_SET_SELECTION` on the editor node when the keyboard's surrounding-text window only sees the current paragraph block, accepts it only when the editor reports exactly the requested range back (`select_range ok how=node`), and reports `block_boundary` when no node selection can be verified.

### Fork beta 47: hang-proof checks, narrow AMOUNT/URL guards, keyboard-typed field text

Every check that reads or validates the observed accessibility nodes — building a turn, `revalidateAction`, the approval summary, the click-block check, the scroll container check, the editor-tree read — runs as one guarded call on the accessibility IPC pool with a hard limit (2.5–4.5 s) instead of running synchronously on the main thread, and the dialog context (`확인` prompt, category/tag edit dialog) is read from the walked observation tree instead of climbing live `parent`/`getChild` IPC. A call that hits the limit logs `validate_timeout` (or `ipc_timeout`), drops the action without typing or tapping, and the next turn shows `direct_check_timeout` with a fresh observation, so `SCROLL`/`BACK`/`CLICK`/`POINTER_TAP` no longer freeze the session silently.

An `AMOUNT` guard now needs an explicit money unit (원, ₩/$, USD, OGQ `C` credit) on a control that can itself be pressed: a bare number (`5`, `01`, `24` — the blog draft count button and the OGQ upload slot labels) and a plain notice `TextView` inside a clickable drop zone are no longer an amount. An OGQ paid fast-review control such as `빠른 심사 등록 40C` stays PROTECTED as a final money action. URL, domain and address-bar suggestion text (`pay.naver.com/pc/history`, `https://point.pay.naver.com/...`) is excluded from the English money-action check, and that check only applies to a short control caption (≤ 40 characters); `Pay`, `Checkout`, `Place order`, `N 결제` and the other final payment/transfer captions keep their guard.

A new action `{"type":"TYPE_KEYS","nodeId":"r…","text":"태그1,태그2 태그3"}` (phone-operator scope, offered field control, ≤ 4000 characters) types the text into the field through the keyboard connection piece by piece; each comma, space or line break is sent as its own input event (Enter as a key event) so a chip/tag input turns every tag into a chip. The web direct-control page offers it as a `키 입력으로 입력` checkbox on tag/keyword fields.

### Fork beta 48: system file/photo picker screens, scroll retry, tag chip hint

A page's file input (for example an OGQ sticker slot in Chrome) hands the screen over to Android's own file or photo picker. Those screens live in system packages with no launcher entry, so a phone-operator session could not see them: the observation came back with no nodes and an empty package (`inApp: false`, app chooser only) and the picture could not be chosen. The installed system pickers — DocumentsUI (`com.google.android.documentsui`, `com.android.documentsui`), the Photo Picker (`com.google.android.providers.media.module`, `com.android.providers.media.module`, `com.android.photopicker`) and the Samsung gallery picker (`com.sec.android.gallery3d`, `com.samsung.android.gallery.provider`) — now join the phone-operator scope's allowed packages (`packageNames`), labelled `파일 선택` / `사진 선택` / `갤러리` as `currentApp`. The picker screen is read like any other allowed screen: its controls are listed, `SCROLL`/`CLICK`/`POINTER_TAP`/`BACK`/`TYPE` work, and the pointer picture can be used to tap a thumbnail. Pickers are never returned in the app chooser (`apps`) and `OPEN_APP` cannot resolve or launch them; they leave the scope when the session ends.

When `rootInActiveWindow` is missing or has an empty package for a moment while a picker window is coming up, `observe()` falls back to an application window of an allowed app from the window list (focused first, then the topmost layer; only windows with real bounds), and the active-window checks in `perform` (`rootNow`) and `foregroundPackage()` use the same allowed window as a fallback.

`SCROLL` verifies that the screen actually moved: after the scroll the phone reads the screen once, and when it is still exactly the same after a short wait (a 저장 toast or saving state can swallow the first scroll) it scrolls one more time before giving the turn back. A screen that already moved is left alone.

The web direct-control page adds a hint under the `키 입력으로 입력` checkbox of a tag/keyword field: a `,` or a space is needed after the last tag too, because the last word only becomes a chip when a separator follows it.

The minimum safety line is unchanged: final 결제/송금/이체/출금/구매하기/바로구매/주문확정 controls and the English money verbs, account/permanent delete, the OGQ `빠른 심사 등록 40C` credit action, a price-only button, the Naver Blog final 발행/등록 when the publish panel or prompt is open, and password/OTP/captcha protection.

### Fork beta 49: the Android Photo Picker bottom sheet, picker adoption at run time, per-node sensitive guard

The file chooser a page's file input really opens on the tablet is the Android system Photo Picker as a bottom-sheet overlay over Chrome (`사진 | 컬렉션` tabs, a standalone Google picker package on recent Google builds, the MediaProvider module on earlier ones, Samsung's own picker on One UI). beta.48 listed picker packages and fell back to application windows, but the sheet still came back as an empty package with no nodes. beta.49:

- `NamedApps.pickers` now covers every package name the picker can carry: `com.google.android.photopicker`, `com.android.photopicker`, `com.google.android.providers.media.module`, `com.android.providers.media.module`, `com.android.providers.media`, `com.samsung.android.providers.media.module`, `com.samsung.android.photopicker`, `com.sec.android.gallery3d`, `com.samsung.android.gallery.provider`, `com.google.android.documentsui`, `com.android.documentsui` (labels `사진 선택` / `파일 선택` / `갤러리`), all declared in the manifest `<queries>`. The installed ones join a phone-operator session's allowed packages.
- When `rootInActiveWindow` is null or belongs to a package outside the scope, `observe()` looks through the whole window list instead of the active root only: any visible window of the scope qualifies (application, system or overlay; never the keyboard), focused first, then the active one, then the topmost layer, with a real root and bounds. The look is repeated up to three times 120 ms apart while the sheet slides up. `foregroundPackage()`, `allowedWindowRoot()` and the active-window check in `perform` use the same picker of windows.
- If no window of the scope is readable and the session is a phone-operator session, the scope restriction (`packageNames`) is lifted for an instant and every window is written to the diagnostic log — `observe_all_windows` with `count` and `w0..w7` lines `package|kind|root|focus|active|bounds|layer`. When a picker-like package the build does not name (`picker|photo|media|gallery|document|file`, `com.google.android.gms`, `android`) is in front with a root, its package is added to the phone-operator scope (`picker_adopted`), labelled from the texts on its window (`사진 선택` / `파일 선택` / `앱 선택` / `시스템 창`). Photo/file pickers are remembered for later sessions; the turn reads the live scope (`scopeApps()`), so `inApp` is true and `currentApp` shows the picker label. A picker package adopted this way is still never offered as an app to open. `selectPhoneApps` records the pickers in scope (`pickers_ready`).
- The accessibility service config adds `flagIncludeNotImportantViews`, and the flags `FLAG_REPORT_VIEW_IDS | FLAG_RETRIEVE_INTERACTIVE_WINDOWS | FLAG_INCLUDE_NOT_IMPORTANT_VIEWS` are re-applied on every scope change.

The sensitive-screen guard is decided per node now (`sensitiveVerdict`): `BLOCK` cancels the observation (a real password field, a credential / one-time-code / card input, a 본인인증 or captcha control, a private agent secret), `SKIP` leaves only that node and its children out of the observation and keeps the screen (a browser's own popup window — Chrome's autofill / password-manager suggestion list that opens with the keyboard up — or a browser toolbar entry that merely mentions 비밀번호/password), `ALLOW` is everything else. A keyboard (IME) window is never the page. Word lists are split: credential words (`비밀번호`, `password`, `passcode`, `인증번호`, `일회용 번호/코드`, `verification code`, `security code`, `카드 번호`, `card number` …) and challenge words (`본인인증`, `보안 키패드`, `보안문자`, `로봇이 아닙니다`, `captcha`). Each decision writes `guard_sensitive` or `guard_skip` to the diag log with `why`, the matched word (`hit`), the class, the resource id, node flags (`flags`), `depth` and window id.

The minimum safety line is unchanged: final 결제/송금/이체/출금/구매하기/바로구매/주문확정 controls and the English money verbs, account/permanent delete, the OGQ `빠른 심사 등록 40C` credit action, a price-only button, the Naver Blog final 발행/등록 when the publish panel or prompt is open, and password/OTP/captcha protection.
