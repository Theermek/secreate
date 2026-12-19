-- Демонстрационные пользователи, пароль у всех demo. Подключается настройкой
-- secreate.demo-users, в рабочей установке её быть не должно.
INSERT INTO app_user (login, name, role, password_hash)
SELECT login, name, role,
       '{bcrypt}$2y$10$KEKUm2QdSdZHNXMlXtc2GOdoDHibR2h7stRLMvzrYoQ55NbGOKVqa'
FROM (VALUES
    ('initiator1', 'Инициатор Первый', 'INITIATOR'),
    ('initiator2', 'Инициатор Второй', 'INITIATOR'),
    ('operator1', 'Оператор Первый', 'OPERATOR'),
    ('operator2', 'Оператор Второй', 'OPERATOR')
) AS demo (login, name, role)
ON CONFLICT (login) DO NOTHING;
