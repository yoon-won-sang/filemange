# FileManager 동작 구조

이 문서는 Netty 기반 비동기 파일 업로드 서버의 동작 구조를 설명합니다.

## 문서 형식 선택

**Markdown(`.md`) + Mermaid**를 선택했습니다.

| 형식 | 장점 | 단점 |
|---|---|---|
| Markdown + Mermaid | Git으로 버전 관리 가능, GitHub·IDE에서 바로 렌더링, 다이어그램을 텍스트로 수정 가능 | 복잡한 레이아웃 표현은 제한적 |
| HTML | 표현력이 좋음 | 유지보수·diff 확인이 어려움 |
| PDF/Word | 배포용으로 좋음 | 코드 변경 시 다시 만들어야 함 |
| 그림 파일만 있는 문서 | 보기 쉬움 | 원본 수정이 어렵고 소스와 어긋나기 쉬움 |

다이어그램을 코드 블록으로 유지하면 소스 코드와 함께 변경 이력을 관리할 수 있습니다.

## 1. 전체 구성도

```mermaid
flowchart LR
    Client["브라우저 / curl<br/>HTTP 클라이언트"]
    Boss["Boss EventLoop<br/>연결 수락"]
    Worker["Worker EventLoop<br/>채널 입출력"]
    Codec["HttpServerCodec<br/>HTTP 메시지 변환"]
    Handler["FileUploadRequestHandler<br/>채널별 1개"]
    Decoder["HttpPostRequestDecoder<br/>요청별 1개"]
    Memory["메모리<br/>작은 파일"]
    Temp["uploads/.tmp-incoming<br/>임시 디스크 파일"]
    Executor["가상 스레드 실행기<br/>blocking 파일 작업"]
    Uploads["uploads/<br/>최종 파일"]

    Client -->|"TCP 연결"| Boss
    Boss -->|"채널 등록"| Worker
    Worker --> Codec
    Codec --> Handler
    Handler --> Decoder
    Decoder --> Memory
    Decoder --> Temp
    Handler -->|"파일 이동 위임"| Executor
    Memory --> Executor
    Temp --> Executor
    Executor -->|"renameTo"| Uploads
    Executor -->|"완료 통지"| Worker
    Worker -->|"HTTP 응답"| Client
```

### 핵심 구분

- **Boss 그룹**: 서버 소켓에서 새 연결을 받아 Worker에게 넘깁니다.
- **Worker 그룹**: 각 클라이언트 채널의 읽기와 쓰기를 담당합니다.
- **가상 스레드 실행기**: 파일 이름 결정과 파일 이동처럼 blocking이 될 수 있는 작업을 EventLoop 밖에서 수행합니다.

## 2. 스레드 모델

```mermaid
flowchart TB
    Main["메인 스레드<br/>서버 시작 후 종료 대기"]
    Boss1["Boss EventLoop<br/>1개 스레드"]
    Worker1["Worker EventLoop A<br/>채널 1~N 담당"]
    Worker2["Worker EventLoop B<br/>채널 1~N 담당"]
    Worker3["Worker EventLoop C<br/>채널 1~N 담당"]
    VT["가상 스레드<br/>파일 이동 작업마다 생성"]

    Main -->|"bind + closeFuture 대기"| Boss1
    Boss1 -->|"연결 배정"| Worker1
    Boss1 -->|"연결 배정"| Worker2
    Boss1 -->|"연결 배정"| Worker3
    Worker1 -->|"execute"| VT
    Worker2 -->|"execute"| VT
    Worker3 -->|"execute"| VT
    VT -->|"ctx.executor로 복귀"| Worker1
```

- 하나의 채널은 하나의 Worker EventLoop에 고정됩니다.
- 같은 채널의 핸들러 호출은 같은 EventLoop 스레드에서 실행됩니다.
- 파일 이동 결과 응답은 가상 스레드에서 직접 쓰지 않고, `ctx.executor().execute(...)`로 원래 EventLoop에 돌아가 전송합니다.
- EventLoop 스레드에서는 파일 이동을 기다리지 않습니다.

## 3. 업로드 시퀀스도

```mermaid
sequenceDiagram
    participant C as 클라이언트
    participant B as Boss
    participant W as Worker EventLoop
    participant H as 업로드 핸들러
    participant D as Multipart 디코더
    participant V as 가상 스레드
    participant F as 파일 시스템

    C->>B: TCP 연결 요청
    B->>W: 새 채널 등록
    C->>W: POST /upload 헤더
    W->>H: HttpRequest 전달
    H->>D: multipart 디코더 생성

    loop 본문 청크 수신
        C->>W: HttpContent
        W->>H: offer(content)
        H->>D: 청크 전달
        D->>F: 큰 파일은 임시파일에 기록
    end

    C->>W: LastHttpContent
    W->>H: finishUpload()
    H->>V: 파일 이동 작업 제출
    V->>F: 안전한 최종 경로 결정
    V->>F: renameTo(finalFile)
    V->>D: destroy로 임시자원 정리
    V->>W: 응답 작업 예약
    W-->>C: 200 Upload OK
    W-->>C: Connection close
```

## 4. 핸들러 상태 전이

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> RequestReceived: HttpRequest 도착
    RequestReceived --> Uploading: POST multipart 디코더 생성
    RequestReceived --> Responding: GET 또는 오류 응답
    Uploading --> Finishing: LastHttpContent 도착
    Uploading --> Responding: 파싱 오류 400
    Uploading --> Closed: 클라이언트 연결 종료
    Finishing --> Responding: 가상 스레드 완료 후 EventLoop 복귀
    Finishing --> Closed: 채널 비활성화
    Responding --> Closed: 응답 전송 후 close
    Closed --> [*]
```

## 5. 파일 데이터가 저장되는 흐름

```mermaid
flowchart TD
    Part["multipart FileUpload 파트"]
    Size{"크기가 시간에 따라 증가"}
    Memory["MixedFileUpload: 메모리 유지"]
    Disk["MixedFileUpload: 임시파일로 전환"]
    TempDir["uploads/.tmp-incoming"]
    DestCheck{"파일명 검증<br/>중복 확인"}
    Rename["renameTo(finalFile)"]
    Uploads["uploads/* 최종 파일"]
    Cleanup["decoder.destroy()<br/>남은 임시자원 정리"]

    Part --> Size
    Size -->|"약 16KB 이하"| Memory
    Size -->|"약 16KB 초과"| Disk
    Disk --> TempDir
    Memory --> DestCheck
    TempDir --> DestCheck
    DestCheck -->|"허용"| Rename
    Rename --> Uploads
    Uploads --> Cleanup
```

- 작은 파일은 메모리에 유지됩니다.
- 큰 파일은 최종 위치가 아닌 임시 디렉터리에 먼저 기록됩니다.
- 실제 본문을 모두 받은 뒤에만 최종 파일로 이동합니다.
- 클라이언트 연결이 중간에 끊기면 임시파일과 메모리 버퍼가 `destroy()`로 정리됩니다.

## 6. 경로별 처리

| 요청 | 처리 | 응답 |
|---|---|---|
| `GET /` | 업로드 폼 HTML 반환 | 200 |
| `GET /health` | 서버 상태 확인 | 200 `OK` |
| `POST /upload` + multipart | 파일 업로드 처리 | 성공 시 200 |
| `POST /upload` + multipart 아님 | 요청 형식 오류 | 400 |
| `POST /upload` + 파일 파트 없음 | 업로드 데이터 오류 | 400 |
| 그 외 메서드/경로 | 지원하지 않는 요청 | 404 |
| 파일 저장 중 예외 | 내부 저장 실패 | 500 |

## 7. 파일명 처리

```mermaid
flowchart TD
    Name["클라이언트가 보낸 파일명"]
    Normalize["백슬래시를 슬래시로 변환"]
    Base["파일명만 추출"]
    Check{"빈 이름 또는 . / .. 인가"}
    Resolve["uploadDir에 붙이고 normalize"]
    Inside{"uploadDir 내부인가"}
    Exists{"같은 이름이 있는가"}
    Unique["test (1).txt 형식으로 변경"]
    Destination["최종 저장 경로"]
    Reject["IOException 발생<br/>500 응답 또는 정리"]

    Name --> Normalize
    Normalize --> Base
    Base --> Check
    Check -->|"예"| Reject
    Check -->|"아니오"| Resolve
    Resolve --> Inside
    Inside -->|"아니오"| Reject
    Inside -->|"예"| Exists
    Exists -->|"예"| Unique
    Exists -->|"아니오"| Destination
    Unique --> Destination
```

예를 들어 `../evil.txt`는 디렉터리 정보가 제거되어 `uploads/evil.txt`로 저장됩니다.

## 8. 자원 정리 시점

| 상황 | 정리 대상 |
|---|---|
| 정상 업로드 완료 | 디코더, 메모리 버퍼, 남은 임시파일 |
| 파일 파트 없음 | 디코더 |
| multipart 파싱 실패 | 디코더 |
| 업로드 도중 클라이언트 연결 종료 | 디코더와 임시파일 |
| 서버 종료 중 작업 제출 실패 | 디코더 |
| 핸들러 예외 발생 | 디코더 정리 후 채널 종료 |

`HttpPostRequestDecoder.destroy()`를 호출하면 해당 요청의 디코더가 보유한 파일 데이터와 메모리 데이터가 정리됩니다.

## 9. 현재 구조의 한계

1. **디코더 작업은 EventLoop에서 수행됩니다.**  
   청크 파싱과 큰 파일의 임시 디스크 기록은 `decoder.offer()` 호출 시점에 일어납니다. 최종 파일 이동만 가상 스레드로 분리했습니다.

2. **응답 후 연결을 닫습니다.**  
   `Connection: close`를 사용하므로 keep-alive 재사용 최적화는 하지 않았습니다.

3. **파일당 최대 크기는 100MB입니다.**  
   전체 요청 크기와 동시 업로드 수를 제한하는 정책은 아직 없습니다.

4. **인증과 다운로드 기능은 없습니다.**  
   현재 범위는 업로드만 제공합니다.

5. **중복 파일명 검사는 완전한 원자 연산이 아닙니다.**  
   동시에 같은 이름으로 업로드하면 경합이 발생할 수 있습니다. 운영 수준에서는 원자적 생성 또는 UUID 파일명을 검토해야 합니다.

## 10. 소스 코드 매핑

| 파일 | 역할 |
|---|---|
| [`src/main/java/com/filemanager/FileManagerApplication.java`](../src/main/java/com/filemanager/FileManagerApplication.java) | 인수 파싱, 서버 시작, shutdown hook |
| [`src/main/java/com/filemanager/server/FileUploadServer.java`](../src/main/java/com/filemanager/server/FileUploadServer.java) | Boss/Worker 구성, 파이프라인 구성, 서버 시작·종료 |
| [`src/main/java/com/filemanager/handler/FileUploadRequestHandler.java`](../src/main/java/com/filemanager/handler/FileUploadRequestHandler.java) | HTTP 라우팅, multipart 처리, 비동기 파일 이동, 응답 전송 |

### 실행

```bash
./gradlew run --args="--port=8080 --upload-dir=uploads"
```

### 확인

```bash
curl http://localhost:8080/health
curl -F file=@test.txt http://localhost:8080/upload
ls -l uploads
```
