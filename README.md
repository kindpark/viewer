[qwmvkdid.duckdns.org](https://qwmvkdid.duckdns.org/)

# 📊 게임 실시간 랭킹 & 커트라인 추이 서비스 (sekai-viewer)

> sekai.best의 JSON API에서 랭킹을 5분마다, GitHub에 공개된 이벤트·카드 마스터 데이터를 매일 새벽 4시에 수집해 DB에 저장하고, 이벤트별 상위 랭킹과 컷트라인 점수 추이를 보여주는 웹 서비스입니다. 카드 이미지는 서버를 거치지 않고 방문자의 브라우저가 외부 CDN에서 직접 불러오며, 조회 결과는 서버 메모리 캐시와 HTTP 캐시로 재사용해 DB 조회와 서버 부담을 줄이도록 설계했습니다.

---

## 💡 개발 배경

3학년 여름방학 당시 개인 NAS를 통해 실시간 랭킹 사이트를 제작해 배포했으나, 10명정도의 동시 이용자 발생 시 **서버 부하 문제**와 **동적 프로필 이미지 로딩 실패** 등의 한계를 경험했습니다. 

이번 프로젝트는 기존 프로젝트의 문제점을 개선하여 **안정적인 데이터 수집, 서버 트래픽 최적화, UI/UX 개선**을 목표로 재설계 및 개발했습니다.

---

## 🛠 기술 스택

| 구분 | 기술 |
| :--- | :--- |
| 백엔드 | Java 21, Spring Boot 4.1 |
| 데이터 접근 | Spring Data JPA, MyBatis |
| 데이터베이스 | PostgreSQL (Supabase) |
| 캐시 | Caffeine, HTTP `Cache-Control` |
| 프론트엔드 | HTML, CSS, JavaScript, Chart.js |
| 배포 | Docker, AWS EC2 |

---

## 📱 주요 화면 및 기능

### 1. 실시간 랭킹 & 순위별 점수 추이 (데스크톱 / 모바일)

5분 간격으로 수집되는 실시간 랭킹 정보를 확인하고, 각 순위를 클릭하여 그 순위의 점수 변화 그래프를 볼 수 있습니다.

| 데스크톱 뷰 | 모바일/태블릿 뷰 |
| :---: | :---: |
| <img width="885" alt="Desktop View" src="https://github.com/user-attachments/assets/a3118558-ebae-4bba-8ea3-6f1684934932" /> | <img width="698" alt="Mobile View" src="https://github.com/user-attachments/assets/a2a45d10-abf1-47e8-ac90-8663fc39c8c0" /> |

---

### 2. 지난 이벤트 랭킹 조회

DB에 저장된 지난 이벤트의 랭킹 및 커트라인 데이터를 조회할 수 있습니다. 수집하지 못한 이벤트는 [백필](#지난-이벤트-채우기-백필)로 채울 수 있습니다.

<img width="918" alt="Past Event Analysis" src="https://github.com/user-attachments/assets/9f3d29b6-60b3-4019-a704-927c48283417" />

---

### 3. 주요 커트라인 필터링

상단 범례의 등수 칸을 클릭하여 원하는 주요 커트라인(10위, 100위 등)만 선택적으로 그래프에 표시할 수 있습니다.

<img width="432" height="539" alt="image" src="https://github.com/user-attachments/assets/a5938084-d2a2-49bb-8330-1c0b4b6c576f" />


---

## 🏗 시스템 아키텍처 & 플로우

### 1. 데이터 수집 및 백그라운드 스케줄링

매일 새벽 4시에 마스터 데이터를 동기화하고, 5분마다 랭킹 스냅샷을 수집합니다. 서버를 시작한 뒤 첫 수집은 10분 뒤에 실행됩니다.

외부 API는 트랜잭션 밖에서 호출하고(연결 5초, 읽기 10초 제한), 플레이어와 스냅샷 저장만 한 트랜잭션으로 묶습니다.

```mermaid
flowchart TD
    A(["5분마다 실행<br/>첫 실행은 시작 10분 뒤"]) --> B["랭킹 API 호출<br/>트랜잭션 밖에서 호출<br/>연결 5초, 읽기 10초 제한"]
    B --> C{"응답이 비었나?"}
    C -->|예| X1(["종료"])
    C -->|아니오| D["이벤트 확인<br/>없으면 이벤트 동기화"]
    D --> E{"같은 시각(분 단위)<br/>스냅샷이 있나?"}
    E -->|예| X2(["수집 생략"])
    E -->|아니오| F{"종료된 이벤트이고<br/>최종본이 이미 있나?"}
    F -->|예| X2
    F -->|아니오| G["25개 등수 스냅샷 생성<br/>카드 ID, 레벨, 특훈 여부 포함"]
    subgraph TX["한 트랜잭션"]
        H["플레이어 upsert<br/>PlayerMapper"] --> I["스냅샷 저장<br/>SnapshotMapper"]
    end
    G --> TX
    I -->|커밋| J["캐시 비움<br/>latestRanking<br/>singleRankTrend"]
    J --> K(["수집 완료 로그"])
    I -.->|실패| L(["전체 취소<br/>오류 로그, 캐시 유지"])
```

### 2. 사용자 요청 처리 흐름

클라이언트 요청 시 캐시를 먼저 확인하고, 없으면 DB에서 조회합니다. 최신 랭킹은 스냅샷과 카드 정보를 조인해 한 번에 가져오며, 카드 이미지는 CDN 주소만 반환합니다.

```mermaid
flowchart TD
    A(["브라우저 (main.js)<br/>5분마다 갱신<br/>행 클릭 시 추가 요청"])
    A --> E1["/api/events<br/>/api/events/current"]
    A --> L1["/api/events/{id}/latest"]
    A --> C1["/api/events/{id}/cutoffs"]
    E1 --> E2["event 조회<br/>JPA"]
    L1 --> L2{"캐시에 있나?"}
    L2 -->|아니오| L3["최신 스냅샷 + 카드 조인 조회<br/>MyBatis"]
    L3 --> L4["캐시에 저장"]
    C1 --> C2{"캐시에 있나?"}
    C2 -->|아니오| C3["수집 시점 목록 조회<br/>JPA"]
    C3 --> C4["최대 15개 시점으로 샘플링"]
    C4 --> C5["샘플 시점 × 등수 조회<br/>JPA"]
    C5 --> C6["캐시에 저장"]
    E2 --> R(["응답 + Cache-Control 60초"])
    L2 -->|예| R
    L4 --> R
    C2 -->|예| R
    C6 --> R
```

### 3. 시스템 아키텍쳐 다이어그램

<img width="1060" height="822" alt="image" src="https://github.com/user-attachments/assets/a31d29da-cd2b-4c19-a711-57faf82058f9" />


### 4. 패키지 구조

도메인별로 나누고, 그 안에서 계층을 구분했습니다.

```
com.example.demo
├─ ranking     랭킹·커트라인 조회 (controller, service, repository, mapper, entity, dto)
├─ event       이벤트 정보 (service, repository, entity)
├─ card        카드 마스터 (mapper, entity)
├─ player      플레이어 (service, repository, mapper, entity)
├─ collector   외부 데이터 수집·백필 (service, dto)
└─ global      공통 설정 (config)
```

### 5. JPA와 MyBatis를 나눈 기준

| 기술 | 사용하는 곳 | 이유 |
| :--- | :--- | :--- |
| JPA | 단건 조회, 목록 조회, 존재 여부 확인 | 메서드 이름이나 짧은 JPQL로 충분 |
| MyBatis | 카드·플레이어 upsert, 스냅샷 저장, 최신 랭킹 조인 | 여러 건을 SQL 한 번으로 저장하고, `ON CONFLICT`와 조인을 SQL로 직접 작성 |

스냅샷은 기본 키를 DB가 만드는 `IDENTITY` 방식이라 JPA의 `saveAll`로는 INSERT가 한 건씩 나갑니다. 이를 MyBatis의 다중 행 INSERT로 바꿨습니다.

---

## 🗄 데이터베이스 구조 (Data Schema)

* **`event`**: 이벤트 ID, 이벤트명, 진행 기간
* **`card_master`**: 카드 이미지 CDN URL, 속성, 레어리티 정보
* **`event_ranking_snapshot`**: 수집 시각별 순위, 점수, 리더 카드 ID·레벨 및 특훈 여부
* **`player`**: 유저 원본 JSON 데이터 (디버깅/기록용)

---

## 🚀 성과 및 최적화 포인트

1. **외부 API 트래픽 최소화**:
   - 스케줄러가 5분마다 1회만 외부 API (`api.sekai.best`)를 호출하여 DB에 캐싱합니다.
   - 사용자 방문자 수에 비례하여 외부 API에 가해지는 요청 부하가 증가하지 않습니다.

2. **서버 대역폭 부하 절감**:
   - 카드 이미지를 백엔드 서버에서 직접 리턴하지 않고, `card_master` 테이블의 **외부 CDN URL**을 브라우저에 전달합니다.
   - 서버의 네트워크 대역폭 소비를 대폭 줄여 안정적인 응답 속도를 유지합니다.

3. **DB 요청 횟수 절감**:
   - 수집할 때 한 건씩 저장하던 스냅샷(회당 25개 등수)과 플레이어를 각각 SQL 한 번으로 저장합니다.
   - 랭킹과 카드를 따로 조회해 합치던 것을 조인 쿼리 한 번으로 바꿨습니다.
   - 조회 결과를 메모리에 캐시하고, 새 스냅샷이 커밋된 뒤에 비웁니다.

---

## ▶️ 실행 방법

### 1. DB 접속 정보 설정

`src/main/resources/application-secret.properties` 파일을 만듭니다. 이 파일은 Git에 올라가지 않습니다.

```properties
spring.datasource.url=jdbc:postgresql://<호스트>:<포트>/<DB 이름>
spring.datasource.username=<사용자>
spring.datasource.password=<비밀번호>
```

### 2. 실행

Java 21이 필요합니다. 실행하면 테이블이 자동으로 생성되고, 10분 뒤부터 설정한 DB에 랭킹이 저장됩니다.

```bash
./gradlew bootRun
```

Docker로 실행할 때는 다음과 같습니다. 접속 정보 파일이 이미지 안에 포함되므로, **빌드한 이미지를 공개 저장소에 올리면 안 됩니다.**

```bash
docker build -t sekai-viewer .
docker run -d -p 8080:8080 sekai-viewer
```

http://localhost:8080 에서 확인합니다. 카드 정보는 새벽 4시에 동기화되므로, 빈 DB로 시작하면 그전까지 기본 이미지가 표시됩니다.

### 지난 이벤트 채우기 (백필)

환경 변수를 넣어 실행하면, 끝난 이벤트에서 빠진 시점의 랭킹을 sekai.best의 기록으로 채웁니다. 이미 저장된 시점은 건너뜁니다. 작업이 끝나면 환경 변수를 빼고 다시 실행합니다.

```bash
docker run -d -p 8080:8080 -e BACKFILL_ENABLED=true -e BACKFILL_FROM=230 -e BACKFILL_TO=230 sekai-viewer
```

| 환경 변수 | 기본값 | 설명 |
| :--- | :--- | :--- |
| `BACKFILL_ENABLED` | `false` | 백필 실행 여부 |
| `BACKFILL_FROM` | `1` | 시작 이벤트 번호 |
| `BACKFILL_TO` | `0` | 끝 이벤트 번호 (`0`이면 DB의 최신 이벤트까지) |
| `BACKFILL_SAMPLES` | `15` | 이벤트당 저장할 시점 수 |
| `BACKFILL_DELAY` | `1000` | 요청 간격 (ms) |

---

## ⚠️ 한계점 & 향후 개선 과제

* **이벤트 종료 타이밍의 스냅샷 누락 가능성**:
  - 서버 다운으로 이벤트 종료 시점의 랭킹을 수집하지 못하고 다음 이벤트가 시작되면, 라이브 API로는 이전 이벤트의 최종 랭킹을 받을 수 없습니다.
  - 이벤트 종료 30분 뒤부터 백필로 채울 수 있지만, 자동이 아니라 직접 실행해야 하며 sekai.best에 해당 시점의 기록이 있어야 합니다.
* **플레이어 구분**:
  - 랭킹 API가 유저 ID를 제공하지 않으면 이름으로 만든 값을 대신 사용하므로, 이름이 같은 유저는 `player` 테이블에서 한 명으로 저장됩니다. 순위와 점수 기록에는 영향이 없습니다.
