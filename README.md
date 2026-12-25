# G2 Bridge

Even Realities G2 안경 앱(Even Hub 플러그인)들이 휴대폰(Android) 기능을 쓰도록 해 주는 **통합 브릿지 앱**입니다.
기능별로 따로 있던 브릿지 앱(카메라, 음악)과 Termux MCP 서버(전화)를 APK 하나, 포트 하나, 토큰 하나로 합칩니다.

```
[Even 앱 WebView]  전화서비스 · Apple Music · Camera AI · (향후 앱)
      │  http://127.0.0.1:8765/v1/<모듈>/…     ws://127.0.0.1:8765/ws
      ▼
[G2 Bridge]  com.charles.g2bridge
  core/                 BridgeService(포그라운드) · BridgeServer(HTTP+WS) · 인증 · CORS · 모듈 레지스트리
  modules/camera/       CameraX 후면 카메라 프레임               ✅ 이식 완료
  modules/media/        MediaSession 제어 (Apple Music)         ⏳ 예정 (music-service/bridge-android)
  modules/phone/        연락처·문자·전화 (Termux MCP 대체)       ✅ 이식 완료
```

| 경로 | 내용 |
|---|---|
| `android/core` | 모듈 계약(`BridgeModule`), 서버, 서비스, 설정. 기능 코드 없음 |
| `android/modules/<id>` | 기능 모듈 (Android 라이브러리). `core`만 의존 |
| `android/app` | 조립용 앱: 모듈 등록(`G2BridgeApp`), 관리 화면(`MainActivity`), 포그라운드 타입 선언 |

## API (공통 규약)

| 요청 | 설명 |
|---|---|
| `GET /health` | `{ok, app, version, api, wsClients, modules:{camera:{title, enabled, state, message?, permissions:{CAMERA:true}, …모듈 상세}}}` (토큰 불필요) |
| `GET /v1/actions` | 모든 모듈의 동작 목록 `{name, description, inputSchema, available}` (향후 MCP 도구 목록으로 그대로 사용) |
| `POST /v1/actions/<모듈>.<동작>` | 동작 실행. 본문 = 인자 JSON → `{ok:true, data}` |
| `*  /v1/<모듈>/<경로>` | 모듈 라우트 |
| `WS /ws?token=` | 토픽 구독 + 동작 호출 (아래) |

- 인증: HTTP는 `x-bridge-token` 헤더, WebSocket은 `token` 쿼리. 서버는 `127.0.0.1`에만 바인딩합니다.
- CORS와 Private Network Access(`Access-Control-Allow-Private-Network`)를 처리합니다. 모듈이 응답에 넣은 헤더는 `Access-Control-Expose-Headers`에 자동 추가됩니다.
- 오류 형식은 모두 같습니다: `{"error":{"code":"MODULE_DISABLED","message":"브릿지 앱에서 'camera' 기능을 켜세요","module":"camera"}}`

| code | HTTP | 의미 |
|---|---|---|
| `UNAUTHORIZED` | 401 | 토큰이 틀림 |
| `NOT_FOUND` / `METHOD_NOT_ALLOWED` | 404 / 405 | 없는 모듈·경로·동작 |
| `BAD_REQUEST` | 400 | 인자 오류 |
| `PERMISSION_DENIED` | 403 | 브릿지 앱에 Android 권한이 없음 |
| `MODULE_DISABLED` | 503 | 브릿지 앱에서 기능이 꺼져 있음 |
| `UNAVAILABLE` | 503 | 켜져 있지만 지금 쓸 수 없음 (시작 중, 카메라 프레임 없음 등) |
| `CONFLICT` | 409 | 상태 충돌 (예: 확인 없이 발송 시도) |
| `INTERNAL` | 500 | 그 밖의 오류 |

### WebSocket 프로토콜

```jsonc
← {"op":"hello","app":"g2-bridge","version":"0.1.0","modules":["camera"]}   // 연결 직후
→ {"op":"sub","topics":["media.state"],"id":1}      ← {"op":"result","id":1,"ok":true}
                                                    ← {"op":"event","topic":"media.state","data":{…}}  // 구독 즉시 현재 값, 이후 바뀔 때마다
→ {"op":"call","id":2,"action":"camera.setZoom","params":{"linear":0.3}}
                                                    ← {"op":"result","id":2,"ok":true,"data":{…}}
→ {"op":"unsub","topics":["media.state"]}
→ {"op":"ping","id":3}                              ← {"op":"result","id":3,"ok":true}
```

토픽은 `<모듈>.<이름>`이고 `camera.*`, `*` 같은 패턴도 쓸 수 있습니다. 서버는 20초마다 WS ping을 보냅니다.

## 모듈: camera

| 요청 | 설명 |
|---|---|
| `GET /v1/camera/frame?maxEdge=1024&q=75&maxBytes=180000` | 최신 프레임 JPEG (긴 변 최대 1600). `maxBytes`를 넘으면 품질을 낮춤. 응답 헤더 `X-Frame-Width/Height`, `X-Frame-Quality`, `X-Source-Width/Height`, `X-Frame-Age-Ms` |
| `GET /v1/camera/status` | `{camera, width, height, frameAgeMs, zoomRatio}` |
| 동작 `camera.status`, `camera.setZoom {linear: 0~1}` | |

CameraX 1920×1440(지원 안 되면 그보다 작은 가까운 크기), 약 5fps로 최신 1장만 긴 변 1600으로 보관합니다. 포그라운드 서비스 `camera` 타입이 필요하므로 **브릿지 앱 화면에서 켜야** 합니다.

## 모듈: phone

| 요청 | 설명 |
|---|---|
| `GET /v1/phone/contacts?q=홍길동&limit=10&initials=auto` | `{query, count, contacts:[{name, phones:[{label, number}], match}]}`. 공백 무시 부분 일치, 정렬은 이름 같음 → 시작 → 포함. **초성 검색**: `ㅎㄱㄷ`·`홍ㄱㄷ`은 항상 일치. `initials=auto`(기본)는 이름 일치가 없을 때 초성만 같은 이름도 돌려줌("구원" → 고운, 음성인식 오인식 보정), `always`는 항상 함께, `never`는 끔. `match`는 `name`/`initials`. 같은 연락처의 번호는 묶고 중복 제거. `label`은 `mobile/home/work/main/other/fax_*` 또는 사용자 지정 라벨 |
| `GET /v1/phone/sms?query=&phoneNumber=&type=all&limit=20&scanLimit=500` | `{count, messages:[{number, received, body, box}]}`. 받은·보낸 문자를 합쳐 최신순. `query`는 본문·번호 전체 기간 검색, `phoneNumber`는 +82/010 형식 차이를 무시하고 비교 |
| `POST /v1/phone/call/preview {phoneNumber}` | 발신하지 않음. `{status:"confirmation_required", phoneNumber, confirmId, expiresInMs}` |
| `POST /v1/phone/call/dial {confirmId}` | 발신 (`TelecomManager.placeCall`, 화면이 꺼져 있어도 동작). `{status:"dialed", phoneNumber}` |
| `POST /v1/phone/sms/preview {to, message}` | 보내지 않음. `{status:"confirmation_required", to, message, parts, confirmId, expiresInMs}` |
| `POST /v1/phone/sms/send {confirmId}` | 발송 후 통신사 결과를 최대 10초 기다림. `{status:"sent"\|"queued", to, parts}`, 실패하면 `SEND_FAILED`(502) |
| 동작 `phone.findContact`, `phone.searchSms`, `phone.previewCall`, `phone.dial`, `phone.previewSms`, `phone.sendSms` | 위와 같은 기능 |

- **확인 2단계는 브릿지가 강제합니다.** `confirmId`는 preview 때 확정한 번호·본문에만 쓸 수 있고, 한 번 쓰면 사라지며, 5분 뒤 만료됩니다(`CONFLICT` 409). 클라이언트 버그로 확인 없이 발신·발송되는 일이 없습니다.
- 권한: `READ_CONTACTS`, `READ_SMS`, `SEND_SMS`, `CALL_PHONE` (브릿지 앱에서 기능을 켤 때 요청).
- 기본 문자 앱이 아니어도 보낸 문자는 시스템이 보낸 문자함에 기록합니다.
- SMS만 검색합니다. 통신사가 MMS(장문·사진)로 보낸 문자는 아직 검색되지 않습니다 (이전 Termux 서버와 같음).

## 새 모듈 추가하기

1. `android/modules/<id>/` 라이브러리 모듈을 만들고 `settings.gradle.kts`에 `include(":modules:<id>")`
2. `BridgeModule` 구현:
   ```kotlin
   class LocationModule : BridgeModule {
       override val id = "location"
       override val title = "위치"
       override val description = "현재 위치를 제공합니다"
       override val permissions = listOf(Manifest.permission.ACCESS_FINE_LOCATION)
       override val foregroundServiceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION // 필요할 때만

       override fun start(ctx: BridgeContext) { /* 센서·리스너 시작, 바뀌면 ctx.events.publish("location.fix", json) */ }
       override fun stop() { }
       override fun status() = ModuleStatus.RUNNING
       override fun routes() = listOf(Route.get("/current") { Reply.Json(current()) })
       override fun actions() = listOf(Action("current", "현재 위치") { current() })
       override fun snapshot(topic: String) = if (topic == "location.fix") current() else null
   }
   ```
3. 모듈 `AndroidManifest.xml`에 권한 선언
4. `app/build.gradle.kts`에 `implementation(project(":modules:<id>"))`, `G2BridgeApp`의 목록에 추가
5. 포그라운드 타입을 쓰면 `app/src/main/AndroidManifest.xml`의 `foregroundServiceType`에 추가

관리 화면의 카드(켜기 스위치, 권한 요청, 상태 표시)는 자동으로 생깁니다. 모듈 전용 화면이 필요하면 `createPanel()`을 구현합니다(카메라 미리보기 참고).

규칙:
- 모듈은 `core`만 의존합니다. 모듈끼리 직접 부르지 않습니다.
- 라우트/동작 핸들러는 서버 작업 스레드에서 돌아갑니다. 공유 상태는 `@Volatile`이나 동시성 컬렉션을 씁니다.
- 실패는 `BridgeError`로 던집니다 (코어가 공통 오류 형식으로 바꿈).
- 같은 기능을 HTTP 라우트와 동작 양쪽에 둘 때는 하나의 함수를 공유합니다.
- 전화·문자처럼 되돌릴 수 없는 동작은 **미리보기 → 확인 ID → 실행** 2단계로 만들고, 확인 ID 없이는 실행하지 않습니다.

## 빌드 / 설치

```bash
cd android
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
./gradlew assembleDebug
~/Library/Android/sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk
```

루트의 `g2-bridge.apk`를 휴대폰으로 옮겨 설치해도 됩니다.

## 사용

1. **이전 G2 Camera Bridge 앱을 정지하거나 삭제**합니다 (같은 포트 8765 사용).
2. G2 Bridge를 열고 **[시작]** → 알림 권한 허용.
3. 기능 목록에서 **카메라** 스위치를 켭니다 → 카메라 권한 허용. "● 실행 중"과 미리보기가 보이면 준비 완료.
4. 화면의 **토큰**을 각 Even 앱 [설정]에 입력합니다 (모든 앱이 같은 토큰을 씁니다).
5. 배터리 최적화에서 이 앱을 **제한 없음**으로 둡니다.

## 마이그레이션 진행 상황

| 단계 | 상태 |
|---|---|
| 1. 코어 (서비스, 서버, 인증, 레지스트리, 관리 화면) | ✅ |
| 2. camera 모듈 이식 + Camera AI 앱 클라이언트 변경 (`/v1/camera/frame`, `/health.modules.camera`) | ✅ (실기기 확인 필요) |
| 3. media 모듈 이식 (MediaHub, NotificationListenerService, `media.state` 토픽, 롱폴링 경로) | ⏳ |
| 4. phone 모듈 (ContactsContract, Telephony.Sms, SmsManager, TelecomManager, 확인 ID) + 전화서비스 앱 0.3.0 (MCP·Termux 제거) | ✅ (실기기 확인 필요) |
| 5. 공통 TS 클라이언트 `client-ts` 후 세 앱 교체 | ⏳ |
| 6. 이전 브릿지 APK 2개 제거 (Termux `server.mjs`는 전화서비스 0.3.0에서 제거됨) / 선택: `/mcp` 어댑터 | ⏳ |
