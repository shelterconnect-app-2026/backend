# B-116 · 조직 저장소 기준 미니 PC 자동 배포

## 현재 기준

백엔드 코드·PR·Backend CI·Dependency security·Mini PC release의 기준은 [`shelterconnect-app-2026/backend`](https://github.com/shelterconnect-app-2026/backend)의 `main`이다. 프론트는 [`shelterconnect-app-2026/frontend`](https://github.com/shelterconnect-app-2026/frontend)를 사용한다. 개인 저장소의 과거 PR 링크는 당시 검증 이력이므로 유지한다.

기존 Ubuntu 미니 PC의 배포기와 GitHub App 인증 모듈에는 개인 저장소 이름·ID가 고정되어 있었다. 로컬 Git의 origin 변경만으로는 운영 배포 대상이 바뀌지 않는다.

## 출처와 인증

- 배포 묶음의 `repository`와 CI 결과의 저장소는 조직 백엔드와 정확히 일치해야 한다. 개인 저장소·다른 포크의 성공한 같은 SHA도 허용하지 않는다.
- 패키징 workflow와 `build()`도 조직 백엔드에서만 배포 묶음을 만든다.
- GitHub App은 조직 `backend` 한 곳(ID `1450170419`)에 Contents·Actions 읽기 권한을 사용한다. 발급 토큰의 저장소 범위·권한·유효 기간을 검사하고 인증 API의 리다이렉트를 따르지 않는다.
- 개인 키와 설치 ID는 미니 PC의 관리자 전용 `/etc/shelterconnect/github-app.json` 및 기존 키 파일에 보관한다. 키·토큰을 GitHub 소스·출력·PR에 복사하지 않는다.
- `backend/scripts/mini_pc/github_app_auth.py`는 실제 Ubuntu 배포 인증 모듈을 기준으로 버전 관리한다. 설치 시 조직 레포 식별자와 설치 ID만 전환하고 기존 개인 키를 재사용한다. 조직에 App 설치가 없으면 접근 권한을 먼저 연결해야 한다.

## 운영 전환 절차

1. 조직의 `backend`에 기존 배포 App을 읽기 전용으로 연결하고, 관리자 전용 사전 검사로 대상 레포·workflow 조회를 확인한다. 검사는 설정을 바꾸지 않는다.
2. 작업 PR의 Backend·Dependency security 검증을 통과한 HEAD를 확인하고 squash merge한다. 같은 main SHA의 Backend·Dependency security·Mini PC release 성공과 배포 묶음의 조직 출처를 확인한다.
3. 관리자 인증으로 기존 배포 타이머를 잠시 정지하고 현재 배포가 끝난 뒤 배포 잠금을 획득한다. 기존 App 설정과 배포 도구를 백업한다.
4. 검토한 `release_bundle.py`, `github_app_auth.py`를 root 소유 도구 디렉터리에 설치하고 App 설정을 조직의 실제 설치 ID·저장소 ID로 전환한다. 기존 배포기·백업·복원·마이그레이션 검사는 유지한다.
5. 새 자격 증명으로 조직 레포 조회와 배포 묶음 검증을 마친 뒤 기존 자동 배포 서비스를 실행한다. 기존의 배포 전 백업과 실패 시 코드 복원을 그대로 사용한다.
6. 실제 적용 SHA, `phase=deployed`, 공개 readiness, 기존 PNG 다운로드, 백엔드·배포 타이머·정기 백업 타이머 상태를 확인한다. 기존 활성 상태로 배포 타이머를 복구한다.

전환 사전 검증 실패 시 설정·도구를 복원하고 기존 서버를 유지한다. 새 소스에서 서비스 배포가 시작된 뒤에는 기존 배포기의 복구 결과를 확인하며, 출처를 개인 저장소로 자동 변경해 재배포하지 않는다. 운영 확인 결과와 실제 SHA는 PR 병합 기록에 남긴다.

API·DB 마이그레이션·기존 이미지·생성 정책 변경은 없다. JAR/파일 묶음의 기존 capability 식별자는 호환성을 위해 유지하며 OS 이전 작업으로 취급하지 않는다. 서버의 비밀 환경변수나 작업자 활성화 설정을 변경하지 않는다.

## 검증과 기록

조직 출처의 인증·설치 ID 확인, 한 저장소 읽기 전용 토큰 범위, 개인 레포/포크 거부, 인증 리다이렉트 거부, 기존 배포 백업·실패 복원 회귀 검사를 실행한다. 로컬·CI 통과와 실제 미니 PC 전환 완료는 구분해서 기록한다.

연결된 Notion 도구가 없어 외부 카드는 미동기화이며, 사용자 요청의 범위·완료 기준을 이 문서와 PR에 기록한다. 개인 레포의 폐기·삭제나 과거 이력 변경은 이 작업에 포함하지 않는다.
