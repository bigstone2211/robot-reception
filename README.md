# ロボット体験 受付端末（画面）

「ロボット体験 受付システム API 仕様書」のサーバー（Cloudflare Workers + D1、`https://robot-kiosk.rione.workers.dev`）を使う、各端末の画面です。
整理券・ブース・時間枠・予約のデータはすべてそのサーバーにあり、このフォルダには画面と発券機アプリだけが入っています。

## 画面

| 画面 | ファイル | 置く端末 | トークン |
|---|---|---|---|
| スタッフ端末 | `public/staff.html` | Sunmi T2s など横長（1920×1080） | STAFF_TOKEN |
| セルフ発券機 | 発券機アプリ（`android/`）に内蔵 | Posiflex 縦型（Android 9 ＋ PP-7600） | KIOSK_TOKEN |
| 呼出モニター | `public/display.html` | 会場のテレビ・モニター | KIOSK_TOKEN |
| 受付チェック | `public/checkin.html` | ハンディターミナル | STAFF_TOKEN |
| お客様の呼出状況 | サーバーの `/t/<publicKey>` | お客様のスマホ（整理券の QR から） | 不要 |

`public/kiosk.html` はブラウザでも開けます（印刷はブラウザの印刷機能）。

## 起動（会場 PC）

1. Node.js（18 以上）を入れておきます。
2. `start.bat` をダブルクリックします。黒い画面に出る `http://<PCのIP>:3000/` を各端末のブラウザで開きます。
   このサーバーは画面のファイルを配るだけで、データは持ちません。
3. 各端末で最初に **接続設定** を開き、サーバー URL（初期値のままで可）とトークンを入れます。
   - スタッフ端末：起動時に設定画面が出ます。あとから「メンテナンス」タブで変更できます。
   - 呼出モニター：最初の画面の「接続設定」ボタン。
   - 受付チェック：右上の「設定」。
   トークンはその端末のブラウザの中だけに保存されます。チャットやファイルには書かないでください。

## 発券機アプリ（Posiflex）

- `android/` を Android Studio で開くか、`android\gradlew.bat assembleDebug` でビルドし、`adb install -r app\build\outputs\apk\debug\app-debug.apk` で入れます。
- `public/` の画面がアプリに同梱されます（画面を直したらアプリを作り直して入れ直す）。
- 画面の左上を 3 秒以内に 5 回タップすると設定が開きます。**発券機トークン（KIOSK_TOKEN）** を入れて保存し、「テスト印刷」で印刷を確認します。
- 整理券の印刷は PP-7600 に直接行います（印刷処理はレジアプリの `UsbReceiptPrinter` を流用）。
- Web 予約の QR（`RKR:〜`）は、待受画面でスキャナにかざすか「Web で予約した方」から読み取ると発券されます。
- キオスクロック（jp.nestbits.kiosk）の対象を切り替えるコマンド：
  ```
  adb -s 64LIPCAE5U shell am broadcast -a jp.nestbits.kiosk.action.SET_TARGET -n jp.nestbits.kiosk/.core.TargetReceiver --es target_package com.example.robotkiosk
  ```
  レジに戻すときは最後を `com.example.pos` にします。

## 仕様書との対応

- 状態は `GET /api/state?since=<version>` を 2 秒ごとに取得します。
- 整理券の QR は `<サーバー>/t/<publicKey>`（モバイル回線からも見られます）。
- 時間枠・営業時間・定員・体験時間・イベント名はサーバーの `wrangler.toml` の `[vars]` で決まり、画面からは変えられません（スタッフ端末の「時間枠」タブで確認できます）。
- 画面から変えられるのは、時間枠の締切・解除、受付の休止・再開、ブースの表示名です。
- 集合時刻（枠の 5 分前）と整理券の注意書きは画面側（`public/common.js`）で決めています。
- 受付チェックは、整理券の QR（`/t/〜`）か番号で待ちの一覧から探し、呼出・体験開始・不在戻しができます（仕様書に「受付済み」の状態はありません）。
