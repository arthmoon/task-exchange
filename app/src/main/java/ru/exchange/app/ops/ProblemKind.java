package ru.exchange.app.ops;

public enum ProblemKind {
    DELIVERY_STALLED("Долго не доставляется", true),
    UNKNOWN_OUTCOME("Исход отправки неизвестен", true),
    RESULT_OVERDUE("Долго нет результата", true),
    CANCEL_STALLED("Отмена не подтверждается", true),
    TECHNICAL_REJECTION("Технический отказ при получении", false),
    TECHNICAL_FAILURE_INFO("Не исполнено по технической причине", false),
    UNPROCESSED_MESSAGE("Неразобранное входящее сообщение", false),
    /** Внешняя система сообщила состояние, противоречащее итогу задания, выставленному без её подтверждения. */
    FACT_CONFLICT("Сведения внешней системы расходятся с итогом задания", false);

    private final String label;
    private final boolean closesItself;

    ProblemKind(String label, boolean closesItself) {
        this.label = label;
        this.closesItself = closesItself;
    }

    public String label() {
        return label;
    }

    /** Закрывается сама, когда исчезает причина; остальные — только действием оператора. */
    public boolean closesItself() {
        return closesItself;
    }
}
