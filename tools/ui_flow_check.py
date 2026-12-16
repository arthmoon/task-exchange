"""Проверка основных сценариев интерфейса в настоящем браузере.

Требует запущенных приложения (:8080) и эмулятора (:8090), Python с пакетом playwright и Chrome.
Запуск: python3 tools/ui_flow_check.py. Путь к браузеру задаётся переменной CHROME.
"""
import asyncio
from playwright.async_api import async_playwright
B="http://localhost:8080"; E="http://localhost:8090"
ok=[]; bad=[]
def check(name, cond): (ok if cond else bad).append(name)
async def main():
    async with async_playwright() as p:
        br = await p.chromium.launch(executable_path=__import__("os").environ.get("CHROME", "/usr/bin/google-chrome"), args=["--no-sandbox"])
        errs=[]
        async def login(user):
            ctx = await br.new_context(viewport={"width":1320,"height":900}); page = await ctx.new_page()
            page.on("pageerror", lambda e: errs.append(str(e)))
            page.on("console", lambda m: errs.append(m.text) if m.type=="error" and not any(code in m.text for code in ("400", "401", "409")) else None)
            await page.goto(B); await page.click(f"button:has-text('{user}')"); await page.wait_for_selector("header.top"); return page
        api = await br.new_context(); req = api.request
        async def scenario(n): await req.post(f"{E}/admin/scenarios/{n}")
        # --- инициатор: создание двойным нажатием
        a = await login("initiator1")
        await a.click("text=Создать задание")
        await a.fill("input[maxlength='200']", "SLOW ООО Проверка формы"); await a.fill("input[inputmode='decimal']", "1234,50")
        btn = a.locator("button:has-text('Отправить')")
        await btn.dblclick()
        await a.wait_for_selector("h1:has-text('Задание №')")
        check("форма создаёт задание и открывает карточку", True)
        await a.goto(B + "/#/tasks"); await a.wait_for_selector("table")
        check("двойное нажатие — одно задание", await a.locator("tr:has-text('Проверка формы')").count() == 1)
        check("сумма с запятой принята", await a.locator("tr:has-text('Проверка формы') >> text=1 234,50").count() == 1)
        # --- отмена через окно подтверждения
        await a.click("tr:has-text('Проверка формы') a"); await a.wait_for_selector("text=Принято в работу", timeout=15000)
        opener = a.locator("button:has-text('Отменить задание')").first
        await opener.click(); await a.wait_for_selector("dialog[open]")
        focused = lambda: a.evaluate("document.activeElement.textContent.trim()")
        check("у опасного действия в фокусе безопасная кнопка", await focused() == "Не сейчас")
        await a.wait_for_timeout(4000)  # за это время проходит опрос данных
        check("опрос данных не переносит фокус на кнопку действия", await focused() == "Не сейчас")
        for _ in range(6): await a.keyboard.press("Tab")
        check("фокус не уходит со страницы под окном", await a.evaluate("document.activeElement.closest('dialog') !== null"))
        await a.keyboard.press("Escape"); await a.wait_for_selector("dialog", state="detached")
        check("после закрытия фокус возвращается на открывшую кнопку", await focused() == "Отменить задание")
        check("Escape не выполняет действие", await a.locator("h1 >> text=Принято в работу").count() == 1)
        await opener.click(); await a.click(".dialog button:has-text('Отменить задание')")
        await a.wait_for_selector("h1 >> text=Отменено", timeout=15000)
        check("отмена до исполнения", True)
        check("после отмены есть «Повторить»", await a.locator("button:has-text('Повторить')").count() == 1)
        await a.click("button:has-text('Повторить')"); await a.wait_for_selector("text=Повтор задания №")
        check("форма повтора заполнена прежними данными", await a.input_value("input[maxlength='200']") == "SLOW ООО Проверка формы")
        # --- пустая форма
        await a.goto(B + "/#/new"); await a.wait_for_selector("form.card"); await a.click("button:has-text('Отправить')")
        check("пустая форма объясняет ошибку", await a.locator(".notice-error").count() == 1)
        # --- технический отказ → оператор
        await scenario("technical-rejection")
        await a.fill("input[maxlength='200']", "ООО Техотказ"); await a.fill("input[inputmode='decimal']", "10"); await a.click("button:has-text('Отправить')")
        await a.wait_for_selector("h1 >> text=Разбирается оператором", timeout=15000)
        check("инициатор не видит блок «Обмен»", await a.locator("h2:has-text('Обмен')").count() == 0)
        o = await login("operator1")
        await o.wait_for_selector("tr:has-text('Технический отказ')")
        await o.click("tr:has-text('Технический отказ') button:has-text('Отложить')")
        await o.click(".dialog button:has-text('Отложить')")
        check("откладывание без причины не проходит", await o.locator(".dialog .notice-error").count() == 1)
        await o.fill(".dialog textarea", "Жду ответа поставщика"); await o.click(".dialog button:has-text('Отложить')")
        await o.wait_for_selector("dialog", state="detached")
        await o.click("button[role=tab]:has-text('Отложенные')"); await o.wait_for_selector("text=Жду ответа поставщика")
        check("проблема в отложенных с причиной", True)
        await a.reload(); await a.wait_for_selector("h1")
        check("статус задания не изменился от откладывания", await a.locator("h1 >> text=Разбирается оператором").count() == 1)
        await o.click("button:has-text('Вернуть в очередь')"); await o.click(".dialog button:has-text('Вернуть в очередь')")
        await o.click("button[role=tab]:has-text('Текущие')"); await o.wait_for_selector("tr:has-text('Технический отказ')")
        check("возврат в текущие", True)
        await o.click("tr:has-text('Технический отказ') button:has-text('Журнал')"); await o.wait_for_selector("tr.details >> text=отложена: Жду ответа поставщика")
        check("журнал проблемы показывает, кто и почему её отложил и вернул", await o.locator("tr.details >> text=возвращена в текущие").count() == 1)
        await o.click("tr:has-text('Технический отказ') >> text=Решить в задании"); await o.wait_for_selector("button:has-text('Отправить повторно')")
        await o.click("button:has-text('Сверить с внешней системой')"); await o.wait_for_selector(".notice >> text=Расхождения нет", timeout=10000)
        check("сверка показывает итог", True)
        await o.click("button:has-text('Отправить повторно')"); await o.click(".dialog button:has-text('Отправить повторно')")
        await o.wait_for_selector("h1 >> text=Выполнено", timeout=20000)
        check("повторная отправка оператором доводит до «Выполнено»", True)
        await o.goto(B + "/#/problems"); await o.click("button[role=tab]:has-text('Закрытые')"); await o.wait_for_selector("tr:has-text('Технический отказ')")
        check("закрытая проблема видна в списке закрытых", True)
        # --- сбой канала и возобновление
        await scenario("access-denied")
        await a.goto(B + "/#/new"); await a.wait_for_selector("form.card")
        await a.fill("input[maxlength='200']", "ООО Канал"); await a.fill("input[inputmode='decimal']", "5"); await a.click("button:has-text('Отправить')")
        await o.wait_for_selector(".channel-blocked", timeout=15000)
        check("строка сбоя канала видна оператору", True)
        await a.wait_for_selector("h1 >> text=Задерживается", timeout=10000)
        check("инициатор видит «Задерживается» и подсказку", await a.locator(".hint >> text=Нет связи").count() == 1)
        await o.click(".channel-blocked button:has-text('Возобновить')"); await o.click(".dialog button:has-text('Возобновить')")
        await o.wait_for_selector(".dialog .notice-error", timeout=10000)
        check("возобновление не проходит, пока причина не устранена", True)
        await o.click(".dialog button:has-text('Не сейчас')")
        await scenario("normal")
        await o.click(".channel-blocked button:has-text('Возобновить')"); await o.click(".dialog button:has-text('Возобновить')")
        await o.wait_for_selector(".channel-open", timeout=10000)
        await a.wait_for_selector("h1 >> text=Выполнено", timeout=20000)
        check("после возобновления задание выполнено", True)
        await o.goto(B + "/#/channel"); await o.wait_for_selector("text=Журнал сбоев")
        check("сбой в журнале", await o.locator("tr:has-text('Нет доступа')").count() >= 1)
        # --- наблюдатель: только чтение
        m = await login("manager1")
        await m.goto(B + "/#/problems"); await m.wait_for_selector("h1")
        await m.wait_for_timeout(800)
        check("у наблюдателя нет кнопок действий в проблемах", await m.locator("button:has-text('Отложить'), button:has-text('Разобрано')").count() == 0)
        await m.goto(B + "/#/all"); await m.click("tr:has-text('Техотказ') a"); await m.wait_for_selector("h2:has-text('Обмен')")
        check("наблюдатель видит обмен, но без действий", await m.locator("button:has-text('Сверить'), button:has-text('Отменить задание'), button:has-text('Повторить')").count() == 0)
        await m.goto(B + "/#/new"); await m.wait_for_timeout(600)
        check("наблюдателю недоступна форма создания", await m.locator("form.card").count() == 0)
        await a.goto(B + "/#/problems"); await a.wait_for_timeout(600)
        check("инициатору недоступен раздел оператора", await a.locator("h1:has-text('Проблемы заданий')").count() == 0)
        # --- истечение сеанса: объяснение и возврат на ту же страницу
        s2 = await login("initiator2")
        await s2.goto(B + "/#/report"); await s2.wait_for_selector(".tile")
        await s2.evaluate("sessionStorage.setItem('exchange.token', 'expired-token')")
        await s2.wait_for_selector(".login .notice", timeout=15000)
        check("при истечении сеанса показано объяснение", "Сеанс завершён" in await s2.locator(".login .notice").inner_text())
        await s2.click("button:has-text('initiator2')"); await s2.wait_for_selector("h1:has-text('Отчёт о выполнении')")
        check("после входа пользователь на прежней странице", True)
        # --- отчёт
        await a.goto(B + "/#/report"); await a.wait_for_selector(".tile")
        check("отчёт показывает выполненные", int((await a.locator(".tile-value").first.inner_text()).strip()) >= 2)
        await br.close()
        print("OK:", len(ok)); [print("  +", x) for x in ok]
        print("FAILED:", bad or "нет"); print("ошибки страницы:", errs or "нет")
try:
    asyncio.run(main())
except Exception as e:
    print("STOPPED after:", ok[-1] if ok else None, "| failed:", bad, "|", str(e)[:200])
