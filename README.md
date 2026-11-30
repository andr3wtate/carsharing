# Carsharing

Backend сервиса поминутной аренды автомобилей. REST API отвечает за бронирование и поездки, WebSocket передаёт изменения доступности машин и уведомления об истечении брони.

## Возможности

- Регистрация, вход и каталог доступных автомобилей с фильтрами по марке, модели и цене.
- Бронирование на 10 минут с автоматическим истечением и защитой от двойной брони.
- Начало поездки с фиксацией тарифа, временное запирание и повторное открытие автомобиля.
- Завершение в заданной зоне с расчётом итоговой стоимости. Повторный запрос возвращает сохранённый результат.
- История поездок и приватные фотографии до и после аренды.

Java 21 · Spring Boot · PostgreSQL 17 · Flyway · Maven

## Локальный запуск

Нужны JDK 21, Docker с Compose и OpenSSL для генерации локального пароля. Maven запускается через обёртку проекта.

Выполните команды из корня репозитория.

```bash
if [ ! -f .env ]; then
  (
    umask 077
    password=$(openssl rand -hex 24) &&
      printf 'CARSHARING_DB_PASSWORD=%s\n' "$password" > .env
  )
fi

docker compose up -d --wait postgres

set -a
. ./.env
set +a

cd backend
./mvnw -DskipTests package
java -jar target/carsharing-backend-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
```

Flyway применяет миграции при старте. Профиль `local` добавляет демонстрационный автопарк. API доступен на `http://127.0.0.1:8080`. Из второго терминала проверьте готовность.

```bash
curl -fsS http://127.0.0.1:8080/actuator/health
```

Порты API и PostgreSQL задаются через `CARSHARING_HTTP_PORT` и `CARSHARING_DB_PORT`. Приватное файловое хранилище можно настроить через `CARSHARING_PHOTO_DIRECTORY`.

## API

- [OpenAPI](docs/api/openapi.yaml)
- [Схема PostgreSQL](docs/diagrams/carsharing-db-schema.drawio)
- [BPMN и Sequence](docs/diagrams/carsharing-bpmn-sequence.drawio)

Изменяющие REST-запросы и кадр STOMP `CONNECT` используют CSRF-токен. Клиент получает токен через `GET /api/auth/csrf` и обновляет его после входа. WebSocket доступен на `/ws`, а текущая бронь или поездка восстанавливается через `GET /api/me/current-rental`.

## Тесты

```bash
cd backend
./mvnw verify
```

Интеграционные тесты запускают отдельный PostgreSQL через Testcontainers. Они проверяют конкурентное бронирование, права доступа, расчёт стоимости, повтор завершения и доставку уведомлений после COMMIT.
