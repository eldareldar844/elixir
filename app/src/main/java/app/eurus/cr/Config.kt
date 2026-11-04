package app.eurus.cr

object Config {
    // Адрес Cloudflare Worker без слэша на конце (см. worker/README.md).
    // Пусто = проверка подписки и обновлений выключена.
    const val SUB_API = "https://eurusdeck.eldarroyale123.workers.dev/"
    // Имя Telegram-бота без @ (кнопка «Подписаться и подтвердить»)
    const val BOT = "eurusdeckbot"

    const val CHANNEL_URL = "https://t.me/eurusdeck"
    const val CHANNEL_NAME = "@eurusdeck"
    const val DEV_URL = "https://developer.clashroyale.com"
    const val PROXY_IP = "45.79.218.79"
}
