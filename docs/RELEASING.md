# Выпуск релизов

Релиз собирается и публикуется GitHub Actions сам. Нужен один раз созданный ключ подписи.

## 1. Создать ключ (один раз, на своём устройстве)

```
bash tools/make-release-key.sh
```

(Termux: `pkg install openjdk-17`.) Скрипт создаёт `keys/avm-release.jks` и `keys/AVM_secrets.txt`.
Папка `keys/` в `.gitignore`. **Сохрани копию `avm-release.jks` и `AVM_secrets.txt` вне репозитория:**
без этого ключа обновить уже установленные приложения будет нельзя. Не отправляй их никому, в том числе в чат.

## 2. Добавить секреты в GitHub

Repo -> Settings -> Secrets and variables -> Actions.

Secrets: `AVM_KEYSTORE_BASE64` (содержимое `keys/AVM_KEYSTORE_BASE64.txt`), `AVM_KEYSTORE_PASSWORD`,
`AVM_KEY_ALIAS`, `AVM_KEY_PASSWORD` (значения в `keys/AVM_secrets.txt`).

Variables: `AVM_CERT_SHA256` (отпечаток из `AVM_secrets.txt`): сборка с чужим ключом будет отклонена.

## 3. Выпустить версию

Поднять `val name = "1.0.0-b2"` в `app/build.gradle.kts` и запушить в `main`. Когда тесты и сборка зелёные,
job `GitHub Release` создаёт релиз `v1.0.0-b2` с подписанным APK. Если релиз для этой версии уже есть,
job пропускается. Версии `-bN` помечаются как предварительные, `-rN` как обычные.
Ручной путь тоже работает: `git tag v1.0.0-b2 && git push origin v1.0.0-b2`.
Без секретов автоматический релиз тихо пропускается, а выпуск по тегу завершается ошибкой.
