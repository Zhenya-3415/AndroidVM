#!/usr/bin/env bash
# Создаёт ключ подписи релизов и готовит значения для секретов GitHub.
# Запускать ОДИН раз на своём устройстве из корня проекта:  bash tools/make-release-key.sh
# Нужен keytool (Termux: pkg install openjdk-17; Kali/Debian: apt install default-jre-headless).
#
# Результат (всё в keys/, этот каталог в .gitignore и никогда не попадает в репозиторий):
#   keys/avm-release.jks            ключ подписи. БЕЗ НЕГО НЕЛЬЗЯ ВЫПУСТИТЬ ОБНОВЛЕНИЕ ТЕХ ЖЕ УСТАНОВОК: сделай копию!
#   keys/AVM_secrets.txt            значения четырёх секретов и переменной AVM_CERT_SHA256 (пароли внутри)
#   keys/AVM_KEYSTORE_BASE64.txt    значение секрета AVM_KEYSTORE_BASE64 отдельным файлом (длинная строка)
#   keystore.properties             для локальной сборки release (тоже в .gitignore)
set -euo pipefail

ALIAS="${AVM_KEY_ALIAS:-androidvm}"
DIR="keys"
JKS="$DIR/avm-release.jks"

command -v keytool >/dev/null || { echo "Не найден keytool. Termux: pkg install openjdk-17"; exit 1; }
[ -f build.gradle.kts ] || { echo "Запусти скрипт из корня проекта (где лежит build.gradle.kts)"; exit 1; }
if [ -e "$JKS" ]; then
  echo "$JKS уже существует. Не перезаписываю: новый ключ не сможет обновить приложения, подписанные старым."
  exit 1
fi

mkdir -p "$DIR"
chmod 700 "$DIR"
umask 077

# Случайный пароль (без символов, которые ломают оболочку). Для PKCS12 пароль ключа равен паролю хранилища
PASS="$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 28)"
[ "${#PASS}" -ge 24 ] || { echo "Не удалось сгенерировать пароль"; exit 1; }

keytool -genkeypair -v \
  -keystore "$JKS" -storetype PKCS12 \
  -alias "$ALIAS" -keyalg RSA -keysize 4096 -validity 36500 \
  -storepass "$PASS" -keypass "$PASS" \
  -dname "CN=AndroidVM, O=Zhenya3415, C=RU" >/dev/null 2>&1

B64="$(base64 < "$JKS" | tr -d '\n')"
SHA="$(keytool -list -v -keystore "$JKS" -storepass "$PASS" -alias "$ALIAS" 2>/dev/null \
  | grep -m1 'SHA256:' | sed 's/.*SHA256: *//' | tr -d ':' | tr 'A-F' 'a-f')"

printf '%s' "$B64" > "$DIR/AVM_KEYSTORE_BASE64.txt"
cat > "$DIR/AVM_secrets.txt" <<TXT
Секреты репозитория (Settings -> Secrets and variables -> Actions -> Secrets -> New repository secret):

AVM_KEYSTORE_PASSWORD = $PASS
AVM_KEY_ALIAS         = $ALIAS
AVM_KEY_PASSWORD      = $PASS
AVM_KEYSTORE_BASE64   = (длинная строка из файла $DIR/AVM_KEYSTORE_BASE64.txt)

Переменная репозитория (там же, вкладка Variables, не секрет): защита от APK с чужим ключом
AVM_CERT_SHA256      = $SHA
TXT
cat > keystore.properties <<TXT
storeFile=$JKS
storePassword=$PASS
keyAlias=$ALIAS
keyPassword=$PASS
TXT
chmod 600 "$DIR"/* keystore.properties

echo
echo "Готово. SHA-256 сертификата: $SHA"
echo "Файлы в $DIR/ : avm-release.jks, AVM_secrets.txt, AVM_KEYSTORE_BASE64.txt"
echo "Дальше: открой AVM_secrets.txt и заведи секреты в GitHub (инструкция в docs/RELEASING.md)."
echo "ВАЖНО: сохрани копию $JKS и AVM_secrets.txt в надёжное место вне телефона и репозитория."
