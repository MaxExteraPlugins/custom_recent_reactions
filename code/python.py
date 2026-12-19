import base64
import json
import threading
import traceback
import zlib

from java import jclass

from org.telegram.messenger import ApplicationLoader, LocaleController

from base_plugin import BasePlugin
from android_utils import run_on_ui_thread
from ui.settings import Divider, Header, Switch, Text

__id__ = "custom_recent_reactions"
__name__ = "Custom Recent Reactions"
__description__ = "Replace the recent reactions in the message reaction panel with your own set."
__author__ = "@itNotMax - @MaxExteraPlugins"
__version__ = "3.3.1"
__icon__ = "MaxExteraPluginsStickers/25"
__min_version__ = "12.10.6"
__app_version__ = ">=12.10.6"

DEFAULT_EMOJI = "\U0001F44D \U0001F44E \u2764 \U0001F525 \U0001F389 \U0001F631 \U0001F622"
PREFS_NAME = "custom_recent_reactions_prefs"
ENTRY_CLASS = "com.exteraplugins.custom_recent_reactions.Main"
DEX_BEGIN = "__DEX_BEGIN__"
DEX_END = "__DEX_END__"


def _prefs():
    return ApplicationLoader.applicationContext.getSharedPreferences(PREFS_NAME, 0)


def _load_reactions():
    try:
        raw = _prefs().getString("reactions", None)
        if raw:
            items = json.loads(raw)
            if isinstance(items, list) and items:
                return [str(x) for x in items]
    except Exception:
        pass
    return list(DEFAULT_EMOJI.split())


def _save_reactions(items):
    try:
        _prefs().edit().putString("reactions", json.dumps(items)).apply()
    except Exception:
        pass


def _is_ru():
    """App language is Russian (falls back to the system locale)."""
    try:
        lc = LocaleController.getInstance()
        if lc is not None:
            loc = lc.getCurrentLocale()
            if loc is not None and str(loc.getLanguage()).lower().startswith("ru"):
                return True
            sys_loc = lc.getSystemDefaultLocale()
            if sys_loc is not None and str(sys_loc.getLanguage()).lower().startswith("ru"):
                return True
    except Exception:
        pass
    try:
        from java.util import Locale
        loc = Locale.getDefault()
        if loc is not None and str(loc.getLanguage()).lower().startswith("ru"):
            return True
    except Exception:
        pass
    return False


def _make_tr(ru):
    def t(en, ru_text):
        return ru_text if ru else en
    return t


class Dex:
    """Loads the embedded DEX module and exposes its static methods.

    Methods are keyed by (name, argc) so overloads like load() /
    load(Context) never collide.
    """

    def __init__(self, entry_class):
        self.entry_class = entry_class
        self.clazz = None
        self.loaded = False
        self._m = {}

    def load(self):
        if self.loaded:
            return True
        if self.clazz is None:
            ctx = ApplicationLoader.applicationContext
            if not ctx:
                raise RuntimeError("no application context")
            data = self._read_payload()
            loader_cls = jclass("dalvik.system.InMemoryDexClassLoader")
            buf = jclass("java.nio.ByteBuffer").wrap(data)
            self.clazz = loader_cls(buf, ctx.getClassLoader()).loadClass(self.entry_class)
            for m in self.clazz.getDeclaredMethods():
                m.setAccessible(True)
                self._m[(str(m.getName()), len(m.getParameterTypes()))] = m
        method = self._m.get(("load", 0))
        if method is None:
            raise RuntimeError("load() not found in dex module")
        method.invoke(None)
        self.loaded = True
        return True

    def unload(self):
        try:
            if self.loaded:
                method = self._m.get(("unload", 0))
                if method is not None:
                    method.invoke(None)
        except Exception:
            pass
        self.loaded = False

    def call(self, name, *args):
        if not self.loaded:
            return None
        method = self._m.get((name, len(args)))
        if method is None:
            return None
        return method.invoke(None, *args)

    def _read_payload(self):
        _dex_b64 = globals().get("_DEX_PAYLOAD")
        if _dex_b64:
            import base64, zlib
            return zlib.decompress(base64.b64decode(_dex_b64))
        with open(__file__, "r", encoding="utf-8") as f:
            text = f.read()
        body = text.split("# " + DEX_BEGIN, 1)[1].split("# " + DEX_END, 1)[0]
        payload = "".join(
            line.strip()[1:].strip()
            for line in body.splitlines()
            if line.strip().startswith("#")
        )
        if not payload:
            raise RuntimeError("embedded dex payload is empty")
        return zlib.decompress(base64.b64decode(payload))



# ============================================================
# MaxExteraPlugins Shared Author & Channel Subscription Module
# ============================================================

# ============================================================
# MaxExteraPlugins Shared Author & Channel Subscription Module
# ============================================================

# ============================================================
# MaxExteraPlugins Shared Author & Channel Subscription Module
# ============================================================
class AuthorChannelHelper:
    CONFIG_URL = "https://raw.githubusercontent.com/MaxExteraPlugins/config/main/links.json"

    DEFAULT_LINKS = {
        "channel_username": "MaxExteraPlugins",
        "channel_url": "https://t.me/MaxExteraPlugins",
        "header": {"ru": "MaxExteraPlugins", "en": "MaxExteraPlugins"},
        "buttons": [
            {"title": {"ru": "Канал автора", "en": "Author's Channel"}, "icon": "msg_channel", "url": "https://t.me/MaxExteraPlugins"},
            {"title": {"ru": "Поддержать автора", "en": "Support author"}, "icon": "msg_share", "url": "https://t.me/itNotMax"},
            {"title": {"ru": "Сообщить о баге", "en": "Report a bug"}, "icon": "msg_help", "url": "https://t.me/itNotMax"}
        ]
    }

    _TEXTS = {
        "install_card_title": {"ru": "Подпишитесь на канал", "en": "Subscribe to channel"},
        "install_card_msg": {
            "ru": (
                "Мы делаем плагины бесплатными и доступными для всех: пожалуйста, "
                "поддержите нас подпиской на официальный канал @MaxExteraPlugins.\n\n"
                "Там публикуются обновления, важные новости и анонсы новых плагинов."
            ),
            "en": (
                "We keep our plugins free and accessible for everyone: please "
                "support us by subscribing to our official channel @MaxExteraPlugins.\n\n"
                "Updates, news, and new plugin announcements are published there."
            )
        },
        "open_channel_btn": {"ru": "Перейти на канал", "en": "Open channel"},
        "remind_later_btn": {"ru": "Напомнить позже", "en": "Remind later"},
        "never_show_btn": {"ru": "Больше не показывать", "en": "Don't show again"},
        "sub_thank_you": {"ru": "Спасибо за подписку на наш канал!", "en": "Thank you for subscribing to our channel!"},
        "settings_channel": {"ru": "Канал автора", "en": "Author's Channel"},
        "settings_donate": {"ru": "Поддержать автора", "en": "Support author"},
        "settings_bug_report": {"ru": "Сообщить о баге", "en": "Report a bug"}
    }

    @classmethod
    def is_ru(cls) -> bool:
        try:
            from org.telegram.messenger import LocaleController
            lang = str(LocaleController.getInstance().getCurrentLocale().getLanguage() or "").lower()
            return lang in ("ru", "be", "uk", "kk")
        except Exception:
            return True

    @classmethod
    def tr(cls, key: str) -> str:
        entry = cls._TEXTS.get(key, {})
        return entry.get("ru" if cls.is_ru() else "en", entry.get("en", key))

    def __init__(self, plugin, icon_sticker=None):
        self.plugin = plugin
        self.icon_sticker = icon_sticker or getattr(plugin, "__icon__", "MaxExteraPluginsStickers/1")
        self._stopped = False
        self._active_dialog = None

    def on_load(self):
        self._stopped = False
        self._active_dialog = None
        self._load_remote_links_async()
        self._check_initial_subscription_flow()

    def on_event(self, event_type):
        try:
            if self._stopped or self.plugin.get_setting("was_subscribed", False):
                return
            name = str(event_type).upper()
            if name.endswith("START") or name.endswith("RESUME"):
                def _bg_check():
                    try:
                        if self._stopped or self.plugin.get_setting("was_subscribed", False):
                            return
                        if self.is_subscribed():
                            def _ui_done():
                                if self._stopped:
                                    return
                                self.plugin.set_setting("was_subscribed", True)
                                self._dismiss_active_dialog()
                                self._notify_subscribed()
                            from android_utils import run_on_ui_thread
                            run_on_ui_thread(_ui_done)
                    except Exception:
                        pass
                from client_utils import run_on_queue, EXTERNAL_NETWORK_QUEUE
                run_on_queue(_bg_check, EXTERNAL_NETWORK_QUEUE)
        except Exception:
            pass

    def on_unload(self):
        self._stopped = True
        self._dismiss_active_dialog()

    def is_allowed(self) -> bool:
        return True

    def _get_links(self) -> dict:
        raw = self.plugin.get_setting("remote_links_cache", None)
        if raw:
            try:
                import json
                data = json.loads(raw)
                if isinstance(data, dict): return data
            except Exception:
                pass
        return self.DEFAULT_LINKS

    def _load_remote_links_async(self):
        def worker():
            try:
                if self._stopped:
                    return
                import time, urllib.request, json
                now = int(time.time())
                last_ts = int(self.plugin.get_setting("remote_links_cache_ts", 0) or 0)
                if now - last_ts < 21600 and self.plugin.get_setting("remote_links_cache", None):
                    if not int(self.plugin.get_setting("resolved_channel_id", 0) or 0):
                        links = self._get_links()
                        self._resolve_channel_in_telegram(links.get("channel_username", "MaxExteraPlugins"))
                    return
                req = urllib.request.Request(self.CONFIG_URL, headers={"User-Agent": "MaxExteraPlugins"})
                with urllib.request.urlopen(req, timeout=4) as resp:
                    if resp.status == 200 and not self._stopped:
                        data = json.loads(resp.read().decode("utf-8"))
                        if isinstance(data, dict):
                            self.plugin.set_setting("remote_links_cache", json.dumps(data))
                            self.plugin.set_setting("remote_links_cache_ts", now)
                            self._resolve_channel_in_telegram(data.get("channel_username", "MaxExteraPlugins"))
            except Exception:
                pass
        from client_utils import run_on_queue, EXTERNAL_NETWORK_QUEUE
        run_on_queue(worker, EXTERNAL_NETWORK_QUEUE)

    def _open_url(self, url: str, view=None):
        try:
            from org.telegram.messenger.browser import Browser
            from org.telegram.messenger import ApplicationLoader
            from client_utils import get_last_fragment
            ctx = None
            if view is not None:
                ctx = view.getContext()
            if ctx is None:
                frag = get_last_fragment()
                if frag is not None:
                    ctx = frag.getParentActivity()
            if ctx is None:
                ctx = ApplicationLoader.applicationContext
            Browser.openUrl(ctx, url)
        except Exception:
            pass

    def _resolve_channel_in_telegram(self, username: str):
        try:
            from org.telegram.messenger import UserConfig, MessagesController
            from org.telegram.tgnet import TLRPC, ConnectionsManager
            from client_utils import RequestCallback
            clean_user = str(username or "").lstrip("@")
            if not clean_user:
                return
            acc = int(UserConfig.selectedAccount)
            mc = MessagesController.getInstance(acc)
            if not mc: return
            req = TLRPC.TL_contacts_resolveUsername()
            req.username = clean_user
            helper_ref = self
            def _on_resolved(response, error):
                try:
                    if helper_ref._stopped or error is not None or response is None:
                        return
                    chats = getattr(response, "chats", None)
                    if chats is not None and chats.size() > 0:
                        try:
                            MessagesController.getInstance(acc).putChats(chats, False)
                        except Exception:
                            pass
                        c = chats.get(0)
                        cid = getattr(c, "id", 0)
                        if cid > 0:
                            helper_ref.plugin.set_setting("resolved_channel_id", int(cid))
                except Exception:
                    pass
            ConnectionsManager.getInstance(acc).sendRequest(req, RequestCallback(_on_resolved, acc))
        except Exception:
            pass

    def is_subscribed(self) -> bool:
        try:
            from org.telegram.messenger import UserConfig, MessagesController, MessagesStorage
            from java.lang import Long as JLong
            links = self._get_links()
            target = str(links.get("channel_username", "MaxExteraPlugins") or "MaxExteraPlugins").lower().lstrip("@")
            saved_cid = int(self.plugin.get_setting("resolved_channel_id", 0) or 0)

            for acc in range(UserConfig.MAX_ACCOUNT_COUNT):
                try:
                    uconf = UserConfig.getInstance(acc)
                    if not uconf.isClientActivated():
                        continue

                    mc = MessagesController.getInstance(acc)
                    storage = MessagesStorage.getInstance(acc)

                    # 1. In-memory check by resolved_channel_id
                    if saved_cid and mc is not None:
                        try:
                            c = mc.getChat(JLong(saved_cid))
                            if c is not None:
                                left = bool(getattr(c, "left", True))
                                kicked = bool(getattr(c, "kicked", False))
                                if not left and not kicked:
                                    return True
                        except Exception:
                            pass

                    # 2. In-memory check by username
                    if mc is not None:
                        try:
                            chat = mc.getUserOrChat(target)
                            if chat is not None:
                                cid = int(getattr(chat, "id", 0) or 0)
                                if cid and not saved_cid:
                                    saved_cid = cid
                                    self.plugin.set_setting("resolved_channel_id", cid)
                                left = bool(getattr(chat, "left", True))
                                kicked = bool(getattr(chat, "kicked", False))
                                if not left and not kicked:
                                    return True
                        except Exception:
                            pass

                    # 3. In-memory dialogs check
                    if mc is not None:
                        try:
                            dialog_lists = []
                            d_chan = getattr(mc, "dialogsChannelsOnly", None)
                            if d_chan is not None and d_chan.size() > 0:
                                dialog_lists.append(d_chan)
                            d_all = mc.getAllDialogs() if hasattr(mc, "getAllDialogs") else getattr(mc, "allDialogs", None)
                            if d_all is not None and d_all.size() > 0:
                                dialog_lists.append(d_all)

                            for d_list in dialog_lists:
                                limit = min(d_list.size(), 300)
                                for i in range(limit):
                                    d = d_list.get(i)
                                    did = getattr(d, "id", 0)
                                    if did < 0:
                                        cid = -did
                                        if saved_cid and cid == saved_cid:
                                            c = mc.getChat(JLong(cid))
                                            if c is not None:
                                                left = bool(getattr(c, "left", True))
                                                kicked = bool(getattr(c, "kicked", False))
                                                if not left and not kicked:
                                                    return True
                                        else:
                                            c = mc.getChat(JLong(cid))
                                            if c is not None:
                                                uname = str(getattr(c, "username", "") or "").lower()
                                                if uname == target:
                                                    if not saved_cid:
                                                        saved_cid = cid
                                                        self.plugin.set_setting("resolved_channel_id", cid)
                                                    left = bool(getattr(c, "left", True))
                                                    kicked = bool(getattr(c, "kicked", False))
                                                    if not left and not kicked:
                                                        return True
                        except Exception:
                            pass

                    # 4. Storage check (SQLite on disk)
                    if storage is not None:
                        if saved_cid:
                            try:
                                if storage.containsLocalDialog(JLong(-saved_cid)):
                                    c_sync = storage.getChatSync(JLong(saved_cid))
                                    if c_sync is not None:
                                        left = bool(getattr(c_sync, "left", True))
                                        kicked = bool(getattr(c_sync, "kicked", False))
                                        if not left and not kicked:
                                            return True
                                    else:
                                        return True
                            except Exception:
                                pass

                        try:
                            db = storage.getDatabase()
                            if db is not None:
                                if saved_cid:
                                    try:
                                        cur = db.queryFinalized("SELECT did FROM dialogs WHERE did = ?", [JLong(-saved_cid)])
                                        if cur is not None:
                                            has_row = bool(cur.next())
                                            cur.dispose()
                                            if has_row:
                                                return True
                                    except Exception:
                                        pass

                                pass
                        except Exception:
                            pass
                except Exception:
                    pass
        except Exception:
            pass
        return False

    def prepend_settings(self, original_items=None) -> list:
        from ui.settings import Header, Text, Divider

        if original_items and any(getattr(x, "text", "") == "MaxExteraPlugins" for x in original_items if type(x).__name__ == "Header"):
            return original_items

        links = self._get_links()
        buttons_config = links.get("buttons")

        author_items = []
        if isinstance(buttons_config, list):
            for btn in buttons_config:
                if not isinstance(btn, dict): continue
                raw_url = btn.get("url")
                if isinstance(raw_url, dict):
                    keys = [
                        getattr(self.plugin, "id", None),
                        globals().get("__id__", None),
                        globals().get("__name__", None),
                        self.plugin.__class__.__name__
                    ]
                    keys += [k.lower() for k in keys if isinstance(k, str)]
                    resolved_url = ""
                    for k in keys:
                        if k and k in raw_url:
                            resolved_url = str(raw_url[k] or "").strip()
                            if resolved_url:
                                break
                    url = resolved_url
                elif isinstance(raw_url, str):
                    url = raw_url.strip()
                else:
                    url = ""

                if not url: continue

                title_data = btn.get("title")
                if isinstance(title_data, dict):
                    title = title_data.get("ru" if self.is_ru() else "en") or title_data.get("en") or title_data.get("ru") or ""
                elif isinstance(title_data, str) and title_data:
                    title = title_data
                else:
                    title = btn.get("title_ru" if self.is_ru() else "title_en") or btn.get("title_ru") or btn.get("title_en") or ""

                if not title: continue
                icon = str(btn.get("icon") or "msg_channel").strip()

                def make_click(u):
                    return lambda v=None: self._open_url(u, v)

                author_items.append(Text(text=title, icon=icon, on_click=make_click(url)))
        else:
            for k, text_key, icon_name in [
                ("channel_url", "settings_channel", "msg_channel"),
                ("donate_url", "settings_donate", "msg_share"),
                ("bug_report_url", "settings_bug_report", "msg_help")
            ]:
                u = str(links.get(k) or "").strip()
                if u:
                    author_items.append(Text(text=self.tr(text_key), icon=icon_name, on_click=lambda v=None, target_u=u: self._open_url(target_u, v)))

        res = []
        if author_items:
            hdr = links.get("header") or "MaxExteraPlugins"
            if isinstance(hdr, dict):
                hdr_text = hdr.get("ru" if self.is_ru() else "en") or hdr.get("ru") or hdr.get("en") or "MaxExteraPlugins"
            else:
                hdr_text = str(hdr)
            res.append(Header(text=hdr_text))
            res.extend(author_items)
            res.append(Divider())

        if original_items:
            res.extend(original_items)
        return res

    def _dismiss_active_dialog(self):
        try:
            if self._active_dialog is not None:
                self._active_dialog.dismiss()
        except Exception:
            pass
        self._active_dialog = None

    def _is_dialog_active(self) -> bool:
        try:
            if self._active_dialog is not None:
                dlg = self._active_dialog.get_dialog() if hasattr(self._active_dialog, "get_dialog") else self._active_dialog
                return bool(dlg is not None and dlg.isShowing())
        except Exception:
            pass
        return False

    def _notify_subscribed(self):
        try:
            from ui.bulletin import BulletinHelper
            BulletinHelper.show_success(self.tr("sub_thank_you"))
        except Exception:
            pass

    def _check_initial_subscription_flow(self):
        def flow():
            try:
                if self._stopped or self.plugin.get_setting("never_show_sub_prompt", False):
                    return

                current_ver = str(getattr(self.plugin, "__version__", globals().get("__version__", "1.0.0")) or "1.0.0")
                last_prompted_ver = self.plugin.get_setting("last_prompted_version", None)

                # Only show on install (last_prompted_ver is None) or update (last_prompted_ver != current_ver)
                if last_prompted_ver is not None and str(last_prompted_ver) == current_ver:
                    return

                if self.is_subscribed():
                    self.plugin.set_setting("last_prompted_version", current_ver)
                    self.plugin.set_setting("was_subscribed", True)
                    return

                if not self._stopped:
                    self._show_subscription_prompt(current_ver)
            except Exception:
                pass
        from client_utils import run_on_queue, EXTERNAL_NETWORK_QUEUE
        run_on_queue(flow, EXTERNAL_NETWORK_QUEUE, 1500)

    def _create_card_content(self, act, title_text, message_text):
        try:
            from android.widget import LinearLayout, TextView, ImageView
            from android.view import Gravity
            from org.telegram.messenger import AndroidUtilities
            from org.telegram.ui.ActionBar import Theme

            dp = AndroidUtilities.dp

            layout = LinearLayout(act)
            layout.setOrientation(LinearLayout.VERTICAL)
            layout.setGravity(Gravity.CENTER_HORIZONTAL)
            layout.setPadding(dp(24), dp(20), dp(24), dp(10))

            sticker_drawable = None
            if self.icon_sticker:
                try:
                    import client_utils as _cu
                    _csd_fn = getattr(_cu, "create_sticker_drawable", None)
                    if callable(_csd_fn):
                        sticker_drawable = _csd_fn(self.icon_sticker, dp(120), dp(120))
                except Exception:
                    pass

            if sticker_drawable is not None:
                iv = ImageView(act)
                iv.setImageDrawable(sticker_drawable)
                lp_iv = LinearLayout.LayoutParams(dp(120), dp(120))
                lp_iv.gravity = Gravity.CENTER_HORIZONTAL
                lp_iv.bottomMargin = dp(14)
                layout.addView(iv, lp_iv)

            if title_text:
                tt = TextView(act)
                tt.setText(title_text)
                tt.setTextSize(19.0)
                tt.setTypeface(AndroidUtilities.bold())
                tt.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
                tt.setGravity(Gravity.CENTER_HORIZONTAL)
                lp_t = LinearLayout.LayoutParams(-1, -2)
                lp_t.bottomMargin = dp(8)
                layout.addView(tt, lp_t)

            if message_text:
                mt = TextView(act)
                mt.setText(message_text)
                mt.setTextSize(15.0)
                mt.setTextColor(Theme.getColor(Theme.key_dialogTextBlack))
                mt.setLineSpacing(float(dp(3)), 1.0)
                mt.setGravity(Gravity.CENTER_HORIZONTAL)
                lp_m = LinearLayout.LayoutParams(-1, -2)
                mt.setLayoutParams(lp_m)
                layout.addView(mt)

            return layout
        except Exception:
            return None

    def _show_subscription_prompt(self, current_ver: str):
        def show():
            try:
                if self._stopped or self._is_dialog_active(): return
                from client_utils import get_last_fragment
                frag = get_last_fragment()
                if not frag: return
                act = frag.getParentActivity()
                if not act: return

                links = self._get_links()
                url = links.get("channel_url", "https://t.me/MaxExteraPlugins")

                from ui.alert import AlertDialogBuilder
                b = AlertDialogBuilder(act)
                content = self._create_card_content(act, self.tr("install_card_title"), self.tr("install_card_msg"))
                if content is not None:
                    b.set_view(content)
                else:
                    b.set_title(self.tr("install_card_title"))
                    b.set_message(self.tr("install_card_msg"))

                def on_open_channel(dialog, which):
                    self._dismiss_active_dialog()
                    self.plugin.set_setting("last_prompted_version", current_ver)
                    self._open_url(url)

                def on_remind_later(dialog, which):
                    self._dismiss_active_dialog()
                    self.plugin.set_setting("last_prompted_version", current_ver)

                def on_never_show(dialog, which):
                    self._dismiss_active_dialog()
                    self.plugin.set_setting("never_show_sub_prompt", True)
                    self.plugin.set_setting("last_prompted_version", current_ver)

                b.set_positive_button(self.tr("open_channel_btn"), on_open_channel)
                b.set_neutral_button(self.tr("remind_later_btn"), on_remind_later)
                b.set_negative_button(self.tr("never_show_btn"), on_never_show)

                def on_dismiss(builder):
                    self.plugin.set_setting("last_prompted_version", current_ver)
                try:
                    b.set_on_dismiss_listener(on_dismiss)
                except Exception:
                    pass

                self._active_dialog = b.show()
                self.plugin.set_setting("last_prompted_version", current_ver)
            except Exception:
                pass
        from android_utils import run_on_ui_thread
        run_on_ui_thread(show)

class CustomRecentReactions(BasePlugin):

    def on_app_event(self, event_type):
        if hasattr(self, "_author_helper"):
            self._author_helper.on_event(event_type)

    def on_plugin_load(self):
        self._unloaded = False
        self._author_helper = AuthorChannelHelper(self, icon_sticker=globals().get("__icon__", "MaxExteraPluginsStickers/1"))
        self._author_helper.on_load()
        self.dex = Dex(ENTRY_CLASS)

        def _bg_load():
            if getattr(self, "_unloaded", False):
                return
            try:
                self.dex.load()
            except Exception:
                self.log("dex load failed:\n" + traceback.format_exc())
                return
            if getattr(self, "_unloaded", False):
                try:
                    self.dex.unload()
                except Exception:
                    pass
                return
            self._push_config()

        threading.Thread(target=_bg_load, daemon=True, name="CRR-init").start()

    def on_plugin_unload(self):
        self._unloaded = True
        if hasattr(self, "_author_helper"):
            self._author_helper.on_unload()
        try:
            if getattr(self, "dex", None):
                self.dex.unload()
        except Exception:
            pass

    # ------------------------------------------------------------------
    # config bridge
    # ------------------------------------------------------------------

    def _setting(self, key, default):
        try:
            return bool(self.get_setting(key, default))
        except Exception:
            pass
        try:
            return bool(_prefs().getBoolean(key, default))
        except Exception:
            return default

    def _push_config(self):
        if not getattr(self, "dex", None) or not self.dex.loaded:
            return
        try:
            cfg = {
                "enabled": True,
                "extra_row": self._setting("extra_row", False),
                "show_standard": self._setting("show_standard", True),
                "reactions": _load_reactions(),
            }
            self.dex.call("pyUpdateConfig", json.dumps(cfg))
        except Exception:
            self.log("push config failed:\n" + traceback.format_exc())

    # ------------------------------------------------------------------
    # settings callbacks
    # ------------------------------------------------------------------

    def _on_extra_row_change(self, value):
        _prefs().edit().putBoolean("extra_row", bool(value)).apply()
        self._push_config()

    def _on_show_standard_change(self, value):
        _prefs().edit().putBoolean("show_standard", bool(value)).apply()
        self._push_config()

    def _on_pick_click(self, view):
        try:
            ctx = view.getContext()
            run_on_ui_thread(lambda: self._open_picker(ctx))
        except Exception:
            self.log("pick click failed:\n" + traceback.format_exc())

    def _open_picker(self, ctx):
        if not getattr(self, "dex", None) or not self.dex.loaded:
            self.log("dex module is not loaded, cannot open picker")
            return
        try:
            self.dex.call("pyShowPicker", ctx)
        except Exception:
            self.log("open picker failed:\n" + traceback.format_exc())

    def _on_reset_click(self, view):
        _save_reactions(list(DEFAULT_EMOJI.split()))
        self._push_config()

    def create_settings(self):
        try:
            items = self._inner_create_settings()
        except Exception:
            items = []
        if hasattr(self, '_author_helper'):
            return self._author_helper.prepend_settings(items)
        return items

    def _inner_create_settings(self):
        ru = _is_ru()
        t = _make_tr(ru)
        return [
            Header(text=t("Custom Recent Reactions",
                          "Свои недавние реакции")),
            Text(
                text=t("Choose reactions",
                       "Выбрать реакции"),
                icon="msg_emoji_smiles",
                on_click=self._on_pick_click,
            ),
            Divider(),
            Switch(
                key="extra_row",
                text=t("Show one more row of reactions",
                       "Показать ещё один ряд реакций"),
                default=False,
                subtext=t("Show up to 14 reactions in the panel instead of 7",
                          "До 14 реакций в панели вместо 7"),
                on_change=self._on_extra_row_change,
            ),
            Divider(),
            Switch(
                key="show_standard",
                text=t("Show standard reactions in the recent list",
                       "Показывать стандартные реакции в списке"),
                default=True,
                subtext=t("Append all standard reactions after your custom set",
                          "Добавляет все стандартные реакции после вашего набора"),
                on_change=self._on_show_standard_change,
            ),
            Divider(),
            Text(
                text=t("Reset to defaults",
                       "Сбросить к стандартным"),
                icon="msg_reset",
                red=True,
                on_click=self._on_reset_click,
            ),
            Divider(),
        ]


# __DEX_BEGIN__
# PLACEHOLDER
# __DEX_END__
