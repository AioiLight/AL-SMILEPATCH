# .mpp の作り方（このプロジェクト用）

このフォルダは公式テンプレート `MorpheApp/morphe-patches-template`
（patcher 2.6.0 / プラグイン 2.1.2）に、ニコニコ用パッチ3ファイルを
組み込み済みのものです。あとはビルドするだけです。

## 1. 必要なもの

- **JDK 21**（テンプレートの CI も 21 を使用。Android Studio 同梱の JDK で可）
- **GitHub Personal Access Token（classic）**、スコープ `read:packages`
  - Morphe のパッケージレジストリ（GitHub Packages）は公開パッケージでも認証必須
  - 作成: GitHub → Settings → Developer settings → Personal access tokens

## 2. 認証情報を置く（どちらか）

`~/.gradle/gradle.properties` に追記:

```
gpr.user = <GitHubユーザー名>
gpr.key = <PAT>
```

または環境変数:

```
export GITHUB_ACTOR=<GitHubユーザー名>
export GITHUB_TOKEN=<PAT>
```

## 3. ビルド

```
cd niconico-patches-build
./gradlew buildAndroid        # Windows は gradlew.bat buildAndroid
```

## 4. 成果物

```
patches/build/libs/patches-1.0.0.mpp
```

（ファイル名のバージョンはルートの gradle.properties の `version`）

## 5. 使い方

- Morphe Desktop にこの .mpp と純正APK（9.20.0 の APKM）を渡してパッチ、または
- GitHub リポジトリとして公開すれば Morphe Manager のパッチソースに追加できる

## 注意

- 対象は jp.nicovideo.android 9.20.0 (485) のみ。難読化名 Lqp8; / Lu1a; は
  このビルド固有なので、他バージョンでは Fingerprint がマッチしません。
- extensions/extension はテンプレート付属のサンプルのまま残してあります
  （このパッチからは参照されません）。

## Extension (Swipe to fullscreen)

- Source: `extensions-src/app/morphe/extension/nicovideo/SwipeFullscreen.java`
  (plain Java, android.jar only; Fragment access via reflection).
- Build: javac (-source 8) against android-28 android.jar, then D8 --min-api 26.
- IMPORTANT: Morphe's extendWith expects the .mpe to be a RAW DEX file
  (it checks the dex magic), not a zip. Put the classes.dex bytes at
  `extensions/extension.mpe` inside the .mpp.
- Patch sources must be compiled with `-jvm-target 11` (extendWith is an
  inline function built for JVM 11).
- SwipeFullscreen v2: the gesture drives the app's own routines via
  reflection (ec6.c(gh6 LANDSCAPE_FULLSCREEN) to enter, fragment H0()
  "Switch to portrait" to exit) instead of setRequestedOrientation.
