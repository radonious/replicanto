-- Начальная схема демонстрационного стенда Hibernate и PostgreSQL.
-- Ядро Replicanto выполняет CRDT-операции в памяти. В пользовательском приложении
-- адаптер работает с таблицами сущностей через JPA-маппинг приложения.
-- Внешние ключи к team и ограничение entity_type = 'team' относятся к этому стенду.

-- Демонстрационная сущность приложения. active_incidents хранит видимое
-- значение поля для чтения через JPA.
CREATE TABLE team (
    id uuid PRIMARY KEY,
    name text NOT NULL,
    active_incidents jsonb NOT NULL CHECK (jsonb_typeof(active_incidents) = 'array')
);

-- Полный снимок CRDT-поля с версией формата и метками удаления.
-- Одна строка на комбинацию типа сущности, её ID и поля.
CREATE TABLE replicanto_crdt_state (
    entity_type text NOT NULL CHECK (entity_type = 'team'),
    entity_id uuid NOT NULL REFERENCES team (id),
    field_id text NOT NULL,
    snapshot jsonb NOT NULL CHECK (jsonb_typeof(snapshot) = 'object'),
    PRIMARY KEY (entity_type, entity_id, field_id)
);

-- Журнал применённых локальных команд. operation_id уникален в базе реплики.
-- Цель, имя и параметры команды используются для проверки повторов.
CREATE TABLE replicanto_applied_operation (
    operation_id uuid PRIMARY KEY,
    team_id uuid NOT NULL REFERENCES team (id),
    command_name text NOT NULL,
    command_params jsonb NOT NULL CHECK (jsonb_typeof(command_params) = 'object')
);
