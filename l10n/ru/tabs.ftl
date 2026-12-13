tabs-all = Все
tabs-unsorted = Несортированные
category-lock-now = Заблокировать
category-close-mode = При закрытии категории
category-close-strict = Строгий
category-close-quiet = Тихий
category-close-explicit = Явный
category-close-working = Завершается операций: { $count }
category-close-interrupt = Прервать сейчас
category-download-subfolder = Подпапка загрузок
category-download-subfolder-default = Основная папка
category-download-subfolder-summary = Например, books/manga. Пустое поле оставляет основную папку выбранного места загрузки.
category-download-subfolder-invalid = Укажи имена папок через / без пустых частей, . и ..
category-unlock-fallback = Если категория осталась заблокирована при входе
category-fallback-last = Последняя доступная вкладка
category-fallback-new = Новая вкладка в «Несортированных»
tabs-incognito = Инкогнито
tabs-empty = Здесь пока нет вкладок
tabs-moved-to = Вкладка перенесена в «{ $name }»
tabs-moved-out = Вкладка убрана из категории
tabs-save-failed = Не удалось записать перенос вкладок. После перезапуска вкладки могут остаться в прежних категориях.
tabs-count-total = Общее число вкладок справа
tabs-count-each = Число вкладок у каждой категории
settings-categories = Категории
categories-mine = Мои категории
categories-summary = { $count ->
    [0] Нет своих категорий
    [one] { $count } категория
    [few] { $count } категории
   *[many] { $count } категорий
}
categories-add = Добавить категорию
categories-note = Новая вкладка открывается в категории, открытой в переключателе вкладок, ссылка - в категории своей страницы. Закреп на новой вкладке можно привязать к категории: он будет открываться в ней.
category-tabs = { $count ->
    [0] Нет вкладок
    [one] { $count } вкладка
    [few] { $count } вкладки
   *[many] { $count } вкладок
}
category-name = Название
category-color = Цвет
category-icon = Иконка
category-icon-pick = Выбрать картинку
category-icon-replace = Заменить картинку
category-icon-formats = SVG, PNG, JPG или WebP
category-icon-remove = Убрать картинку
category-icon-bad = Не удалось прочитать картинку
category-place = Место в списке
category-delete = Удалить категорию
category-delete-confirm = Удалить категорию «{ $name }»? Её вкладки останутся во «Все».
incognito-summary = Скриншоты, закрытие при выходе, разблокировка
incognito-secure = Запретить скриншоты
incognito-secure-summary = Вкладки инкогнито не попадут на скриншоты, запись экрана и в список недавних приложений
incognito-lock = Вход по разблокировке
incognito-lock-summary = Вкладки инкогнито видны только после отпечатка или PIN; после выхода из браузера снова закрыты
incognito-locked = Вкладки инкогнито заблокированы
incognito-unlock = Разблокировать
incognito-unlock-reason = Открыть вкладки инкогнито
incognito-show-tabs = Открыть список вкладок
ntp-pin-category = Категория: { $name }
category-locked = Категория «{ $name }» заблокирована
category-unlock-reason = Открыть категорию «{ $name }»
category-lock = Замок
category-lock-none = Без замка
category-lock-none-summary = Вкладки и история категории видны всем, у кого в руках открытый браузер
category-lock-device = Разблокировка телефона
category-lock-device-summary = Открывается тем же, чем телефон: PIN, графическим ключом, паролем или отпечатком. Кто знает PIN телефона, откроет и категорию. Если снять блокировку экрана, история категории пропадёт
category-lock-password = Пароль категории
category-lock-password-summary = Свой пароль, его знаете только вы. Забыли - историю категории не вернуть
category-lock-both = Пароль и телефон
category-lock-both-summary = Нужно и то, и другое: PIN телефона без пароля не поможет, пароль без этого телефона тоже
category-password-new = Пароль категории
category-password-new-warning = Забытый пароль не восстановить: история категории пропадёт вместе с ним
category-protect-downloads = Защищать скачанные файлы
category-protect-downloads-summary = Файлы из этих вкладок сразу попадают в защищённое хранилище и не видны в загрузках
containers-title = Контейнеры
containers-summary = { $count ->
    [0] Отдельные cookie и входы на сайты
   *[other] Контейнеров: { $count }
}
containers-add = Добавить контейнер
containers-note = Вкладки одного контейнера делят cookie и данные сайтов только между собой: в разных контейнерах можно войти на один сайт под разными именами. Страница открывается в контейнере пунктом меню «Открыть в контейнере…» или через категорию, у которой он выбран. Пароли, история и разрешения сайтов общие.
container-none = Без контейнера
container-in = Контейнер «{ $name }»
container-delete = Удалить контейнер
container-delete-confirm = Удалить контейнер «{ $name }»? Его вкладки закроются, а cookie и данные сайтов из него сотрутся.
category-container = Контейнер для новых вкладок
menu-open-in-container = Открыть в контейнере…
categories-unreadable = Список категорий не читается. Исходные данные сохранены, редактирование недоступно.
categories-entry-unreadable = Запись категории № { $index } повреждена. Исходный список сохранён, редактирование недоступно.
