package ru.exchange.app.auth;

import ru.exchange.app.common.ApiException;

public record CurrentUser(long id, String login, String displayName, Role role) {

    public boolean is(Role r) {
        return role == r;
    }

    /** Проверка права на сервере: действие доступно только перечисленным ролям. */
    public void require(Role... allowed) {
        for (Role r : allowed) {
            if (role == r) {
                return;
            }
        }
        throw ApiException.forbidden("Действие недоступно для вашей роли");
    }
}
