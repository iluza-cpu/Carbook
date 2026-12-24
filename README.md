# 내차계부 (My Carbook) - GitHub Actions APK 자동 빌드 포함

`index.html`을 수정하고 커밋할 때마다 GitHub Actions가 자동으로 안드로이드 APK를 빌드해 주는 패키지입니다.

## 포함된 핵심 파일
- `index.html`: 차계부 웹앱 본체 (수정 시 자동 APK 빌드 트리거)
- `.github/workflows/build-apk.yml`: GitHub Actions 안드로이드 APK 자동 빌드 워크플로우
- `capacitor.config.json` / `package.json`: Capacitor 안드로이드 패키징 설정
- `icon-source.png` / `res/mipmap-*`: iOS 리퀴드 글라스 앱 아이콘 원본(1024px)과 Android mipmap 전 해상도 리소스(`ic_launcher`, `ic_launcher_round`, adaptive `foreground`/`background`, `mipmap-anydpi-v26` XML). APK 빌드 시 자동 적용됩니다.
- `icon-512.png` / `icon-192.png` / `apple-touch-icon.png`: 위 아이콘에서 생성한 웹/PWA 아이콘
- `manifest.json` / `sw.js`: GitHub Pages PWA 배포도 함께 지원

## 사용 방법
1. GitHub 새 저장소(Public)에 이 ZIP 압축을 푼 모든 파일과 `.github/workflows/build-apk.yml`을 업로드합니다.
2. 저장소 상단 **Actions** 탭에서 `Build Android APK` 워크플로우가 완료(초록색 체크)될 때까지 2~3분 기다립니다.
3. 완료된 실행 항목을 눌러 하단 **Artifacts → `my-carbook-apk`**를 다운로드하고 압축을 풀어 `app-debug.apk`를 스마트폰에 설치합니다.
4. 이후 `index.html`을 GitHub에서 직접 수정하고 `Commit changes`를 누를 때마다 새 APK가 자동으로 빌드됩니다.

## MacroDroid 자동 주유 연동 (설치형 APK용)
- URL 열기 동작에 아래 주소를 넣으면 설치된 `내차계부` 앱이 바로 열리며 주유 감지 카드가 뜹니다:
  `mycarbook://open?type=fuel&amount={lv=amount}&station=GS칼텍스`
