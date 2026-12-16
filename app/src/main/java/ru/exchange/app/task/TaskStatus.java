package ru.exchange.app.task;

public enum TaskStatus {
    SENDING("Отправляется", false),
    ACCEPTED("Принято в работу", false),
    OPERATOR_REVIEW("Разбирается оператором", false),
    CANCEL_REQUESTED("Отмена запрошена", false),
    COMPLETED("Выполнено", true),
    NOT_EXECUTED("Не исполнено", true),
    REJECTED("Отклонено", true),
    CANCELLED("Отменено", true);

    private final String label;
    private final boolean terminal;

    TaskStatus(String label, boolean terminal) {
        this.label = label;
        this.terminal = terminal;
    }

    public String label() {
        return label;
    }

    /** Финальный статус — подтверждённый факт, дальше не меняется. */
    public boolean isFinal() {
        return terminal;
    }
}
