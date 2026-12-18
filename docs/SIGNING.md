# Подпись APK

Все релизы подписываются **одним и тем же ключом**: Android ставит обновление поверх установленного приложения, только если подпись совпадает. Потеряешь ключ — обновить уже установленные копии будет нельзя (только удалить и поставить заново).

Ключи и пароли в репозиторий не попадают: `keys/`, `*.jks`, `*.keystore`, `*.p12`, `keystore.properties` и т. п. лежат в `.gitignore`, а CI падает, если такой файл оказался в git.

## CI (GitHub Actions)

Секреты репозитория (Settings → Secrets and variables → Actions):

| Секрет | Значение |
|---|---|
| `AVM_KEYSTORE_BASE64` | keystore в base64 (`base64 -w0 keys/avm-release.jks`) |
| `AVM_KEYSTORE_PASSWORD` | пароль хранилища |
| `AVM_KEY_ALIAS` | алиас ключа (`androidvm`) |
| `AVM_KEY_PASSWORD` | пароль ключа (для PKCS12 совпадает с паролем хранилища) |

Необязательно: переменная репозитория (Variables) `AVM_CERT_SHA256` — отпечаток сертификата (hex, без двоеточий). Если она задана, CI не выпустит APK, подписанный другим ключом.

Без секретов (например, PR из форка) CI собирает debug-APK. Он подписан случайным ключом раннера и в релиз не попадает: задание `release` требует подписанный APK.

## Локально и вручную

1. Положи keystore в `keys/avm-release.jks`, скопируй `keystore.properties.example` в `keystore.properties` и заполни.
2. `./gradlew assembleRelease` — APK подпишется сам.
3. Подпись готового APK вручную (Android SDK build-tools):

```
apksigner sign --ks keys/avm-release.jks --ks-key-alias androidvm --out AndroidVM-signed.apk AndroidVM-unsigned.apk
apksigner verify --print-certs AndroidVM-signed.apk
```

## Резервная копия

Храни keystore и пароли минимум в двух местах вне репозитория (менеджер паролей, зашифрованный диск). Скомпрометированный ключ заменить нельзя без переустановки приложения у всех пользователей.
