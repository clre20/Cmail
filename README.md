# Cmail

Cmail 是 Paper 伺服器（1.21.11 ～ 26.x，Java 21 以上）用的虛擬郵件與禮包系統。本插件預設採用 SQLite 本地資料庫儲存郵件數據（也可改用 MySQL，換類型時啟動自動搬移舊資料），並支援 Vault 經濟系統。具備完整的 NBT 道具保存能力，可供管理員打包禮包並進行批次指令分發，適用於伺服器道具發放與自動化商城整合。


> **版本檢查提示**：若伺服器有安裝 [HttpHub](https://github.com/clre20/HttpHub)，本插件自動由 HttpHub 集中處理版本檢查與管理員登入通知，避免各插件自開連線與背景執行緒。

## 功能特性

* **安全防護機制**：
  * 當玩家在「放入附件」或「編輯禮包」時，若因異常斷線、伺服器重載或非正常關閉選單，系統會自動將所有道具退回玩家背包。若背包空間不足，則會自然掉落於玩家所在的世界座標，防止道具遺失或複製漏洞。
  * 唯讀選單禁止 Shift 點擊與拖曳，附件不會被異常拿出。
  * 領取附件前會先在背包複本上模擬放入（可疊加的空間也算），放不下時提示還差幾件，不會領到一半。
  * 郵件寫入資料庫失敗時，附件退回寄件人並退還寄信費用，不會出現「顯示已寄出但東西不見」的情況。
  * 寄件人或領取的玩家剛好離線、或插件正在關閉時，寫不進資料庫的附件會暫存到 `recovery/<玩家UUID>/`，1 分鐘後與下次啟動時自動寄回給本人，成功後刪除暫存檔。
* **NBT 禮包範本系統**：
  * 管理員可在遊戲內打開 36 格介面，將含有自訂 NBT 數據（如自訂金幣、特殊標籤道具、Lore 武器）擺放完成並進行打包。
  * 禮包存在 `packs/` 資料夾，名稱可用 `/` 分子資料夾分類（例如 `vip/新手禮包`，最多 3 層）；每段只能用文字、數字、`_`、`-`，無法存到 `packs/` 以外的位置。Tab 補全會列出子資料夾裡的禮包。
  * 支援通過主機或控制台指令（支援以逗號分隔多位玩家名稱）將打包好的禮包範本直接分發給多位玩家。
* **控制台指令整合**：
  * 提供 `consolesend` 與 `sendpack` 指令，可直接由控制台、RCON 或外部腳本調用以發送郵件與物品。
* **管理員後台審查**：
  * 管理員可調閱全伺服器所有歷史信件。內建安全鎖機制，解鎖後始可修改信件內文、調整信件附件，並支援在確認後永久刪除郵件。
  * 群發郵件（全服、已綁定 Discord 的玩家等）在後台合併成一個箱子，點開可查看每一封；可一次修改內容、覆蓋附件（全部或只覆蓋沒動作的）、刪除（全部或只刪已領完的）；被退回的郵件留在群組裡並標示「已退回」。
  * 群發郵件的附件在資料庫只存一份，玩家領取或管理員單獨修改後才另外存該玩家的那份，玩家很多時資料庫不會跟著倍增。
* **Vault 經濟整合**：
  * 可啟用發信手續費與附件手續費，並在玩家寄信時顯示扣款確認界面。
  * 扣款以經濟插件的回應為準：被拒絕（例如餘額在確認期間被花掉）就不寄出，附件退回背包。
* **發信人自訂**：
  * 系統發送的信件（如禮包、後台信件）之發信人名稱可於 `messages.yml` 中自由配置，支援色彩代碼。
* **自動清理機制**：
  * 定時自動清理過期郵件，可設定保留天數及是否清理未讀/含附件郵件。
  * 收件箱會顯示每封信還剩幾天被清除；會清掉未領附件時，玩家登入會收到「即將過期」提醒。
* **定時寄送**：`/cmail schedule 2h Steve 活動獎勵`，到時間才出現在收件箱，送達時通知線上玩家。
* **草稿箱**：寄信介面按「存成草稿」把內容與附件存起來，之後從 `/cmail drafts` 取回再寄。
* **封鎖名單**：`/cmail block <玩家>` 後對方無法寄信給你（管理員不受限）。
* **內容限制**：郵件內容最長 `message.max-length` 字；`&` 色碼需要 `cmail.color` 權限（預設 OP），避免玩家寄出亂碼字、隱形字。
* **管理員後台強化**：總表可篩選（全部／附件未領／未讀／已退回／排程中）與搜尋（玩家名稱或內容關鍵字），並有操作日誌記錄改附件、刪信、群發等動作，日誌會依保留天數自動清除。
* **DiscordLink 整合 (`link_dc_player` / `online_link_dc_player`)**：
  * 收件者填入 `link_dc_player`，即可一次寄信給所有已綁定 Discord 的玩家。
  * 收件者填入 `online_link_dc_player`，則只寄給已綁定 Discord 且目前在線上的玩家 (`link_dc_player` 的升級版，適合線上活動獎勵)。
  * 名單優先透過 DiscordLink 的 API 取得；DiscordLink 沒有啟用時，才從它的 SQLite 資料庫以唯讀方式讀取（DiscordLink 使用 MySQL 時需要它啟用中）。
  * 資料庫位置會自動依照 DiscordLink 的 `config.yml` 中 `database.sqlite-file-name` 判斷 (預設 `plugins/DiscordLink/database.db`)。
  * 支援 `send`、`sendpack`、`consolesend` 三個指令，皆需 `cmail.admin` 權限。

## 指令與權限

本插件主指令為 `/cmail`。

| 指令 | 說明 | 執行端 | 權限節點 | 預設 |
| :--- | :--- | :--- | :--- | :--- |
| `/cmail` 或 `/cmail mail` | 開啟個人收件箱 GUI | 僅限玩家 | `cmail.use` | 所有人 |
| `/cmail send <玩家 或 all 或 link_dc_player 或 online_link_dc_player> <訊息>` | 撰寫郵件並開啟附件放置 GUI（`all` 發給全服、`link_dc_player` 發給所有已綁定 Discord 的玩家、`online_link_dc_player` 發給已綁定 Discord 且在線上的玩家） | 僅限玩家 | `all` / `link_dc_player` / `online_link_dc_player` 需 `cmail.admin` / 普通為 `cmail.use` | 所有人 |
| `/cmail help` | 顯示指令說明清單 | 遊戲內 / 控制台 | `cmail.use` | 所有人 |
| `/cmail schedule <時間> <收件者> <訊息>` | 定時寄送，時間如 `30m`、`2h`、`1d12h`、`2026-12-25_20:00` | 僅限玩家 | `cmail.schedule`（全服、Discord 對象另需 `cmail.admin`） | OP |
| `/cmail drafts` | 開啟草稿箱 | 僅限玩家 | `cmail.use` | 所有人 |
| `/cmail block <玩家>` / `/cmail unblock <玩家>` | 封鎖、解除封鎖寄件人 | 僅限玩家 | `cmail.use` | 所有人 |
| `/cmail blocklist` | 開啟封鎖名單（點擊解除） | 僅限玩家 | `cmail.use` | 所有人 |
| `/cmail logs` | 開啟管理員操作日誌 | 僅限玩家 | `cmail.admin` | OP |
| `/cmail admin` | 開啟管理員審查選單 | 僅限玩家 | `cmail.admin` | OP |
| `/cmail reload` | 重新載入 `config.yml` 與 `messages.yml` | 遊戲內 / 控制台 | `cmail.admin` | OP |
| `/cmail version` | 查看版本並向 GitHub 檢查更新 | 遊戲內 / 控制台 | `cmail.version` | OP |
| `/cmail savepack <禮包名稱>` | 在遊戲內打包道具為禮包範本（可用 `/` 分子資料夾，例如 `vip/新手禮包`） | 僅限玩家 | `cmail.admin` | OP |
| `/cmail sendpack <玩家1,玩家2,... 或 all 或 link_dc_player 或 online_link_dc_player> <禮包名稱> <訊息>` | 發送禮包範本給指定玩家、全服或所有已綁定 Discord 的玩家 | 遊戲內 / 控制台 | `cmail.admin` | OP |
| `/cmail consolesend <玩家1,玩家2,... 或 link_dc_player 或 online_link_dc_player> <訊息> [材質:格位:數量]...` | 透過純指令發送特定排列的道具給多位玩家或所有已綁定 Discord 的玩家 | 遊戲內 / 控制台 | 控制台無限制 / `cmail.admin` | OP |

> 指令別名：`/mail` 等同 `/cmail`。
>
> 收件者關鍵字：
> * `all`：伺服器上所有曾加入過的玩家。
> * `link_dc_player`：所有已透過 DiscordLink 綁定 Discord 的玩家（需安裝 DiscordLink，名單於發送當下讀取）。
> * `online_link_dc_player`：已綁定 Discord 且發送當下在線上的玩家。

## 使用範例

### 1. 打包並發送自訂 NBT 道具
1. 管理員將自訂道具放入快捷欄，在遊戲內執行：
   ```bash
   /cmail savepack cash_v1
   ```
2. 將道具放入前 27 格，點擊右下角儲存並關閉。
3. 於控制台或遊戲內發送給指定玩家：
   ```bash
   cmail sendpack playerA,playerB cash_v1 感謝贊助，這是您的禮包。
   ```
   想分類時可以用子資料夾，例如 `/cmail savepack event/2026/cash_v1`，發送時名稱也一樣寫 `event/2026/cash_v1`。
   或是發送給全服所有玩家（需 cmail.admin 權限、OP 或控制台執行）：
   ```bash
   cmail sendpack all cash_v1 感謝大家的支持，這是全服補償禮包！
   ```

### 2. 控制台直接發送基本道具
控制台發送 64 個鑽石在第 4 格，16 個金錠在第 22 格給特定玩家：
```bash
cmail consolesend smart 這是您的活動獎勵 DIAMOND:4:64 GOLD_INGOT:22:16
```

### 3. 寄給所有已綁定 Discord 的玩家
遊戲內撰寫並放入附件（需 `cmail.admin`）：
```bash
/cmail send link_dc_player 感謝綁定 Discord，這是您的綁定獎勵！
```
控制台發送禮包範本：
```bash
cmail sendpack link_dc_player cash_v1 感謝綁定 Discord，這是您的綁定獎勵！
```
控制台直接發送道具：
```bash
cmail consolesend link_dc_player 綁定獎勵 DIAMOND:0:5
```
* 若找不到 DiscordLink 資料庫，會提示 `link-dc-unavailable` 訊息並在控制台顯示詳細原因，郵件不會寄出。
* 若目前沒有任何玩家綁定，會提示 `link-dc-empty` 訊息。
* 將 `link_dc_player` 換成 `online_link_dc_player` 即可只寄給在線上的綁定玩家；若沒有任何綁定玩家在線上，會提示 `online-link-dc-empty` 訊息。
* 寄出後，在線上的收件者會立即收到新郵件提示。

## 設定檔

所有顯示文字（聊天訊息、介面標題、物品名稱與說明、發信人名稱）都在 `messages.yml`，可自行修改；從舊版升級時，`config.yml` 裡的文字會在第一次啟動時自動搬過去。

> **設定檔自動補齊**：啟動或執行 `/cmail reload` 時，`config.yml`、`messages.yml` 缺少的項目會自動補上預設值與註解，原有的值不會被覆蓋。`help-menu` 會保留自訂內容，只把舊版錯誤的 `/cmail sendall` 改成 `/cmail send all`，並補上 `link_dc_player`／`online_link_dc_player` 說明。

| 項目 | 說明 | 預設 |
| :--- | :--- | :--- |
| `update-checker.check-on-startup`／`notify-on-join` | 啟動時檢查更新／管理員登入提醒 | `true`／`true` |
| `sounds.enabled`／`error`／`open-gui` | 操作音效開關、錯誤音效、開啟介面音效 | `true` |
| `gui.*` | 各介面按鈕與背景使用的物品材質 | — |
| `cooldown.enabled`／`seconds` | 寄信冷卻 | `true`／`10` |
| `economy.enabled`／`cost-send-mail`／`cost-per-attachment` | 寄信費用（需要 Vault）、每個附件加收的費用 | `false`／`10.0`／`5.0` |
| `expiration.enabled`／`days`／`delete-unread` | 自動清理過期郵件、保留天數、是否連未讀郵件也刪 | `true`／`30`／`false` |
| `database.type` | `sqlite` 或 `mysql`（改了要重開服；換類型時會自動搬移舊資料；MySQL 斷線時，寫入失敗後下一次存取會立即重新連線） | `sqlite` |
| `database.sqlite-file`／`database.mysql.*` | SQLite 檔名／MySQL 連線、資料表前綴、連線參數 | `mails.db` |

## 檢查更新

* 啟動時在背景向 GitHub Releases 檢查一次，結果快取 10 分鐘，不會定時輪詢。
* 具備 `cmail.version` 權限的玩家登入 3 秒後，若有新版本會收到提醒。
* `config.yml` 的 `update-checker.check-on-startup`、`update-checker.notify-on-join` 可分別關閉。
* 有安裝 HttpHub 時改由 HttpHub 統一檢查與提醒，不會重複。

---

# Cmail

Cmail is a virtual mail and gift package plugin for Paper servers (1.21.11 – 26.x, Java 21+). It stores mail in a local SQLite database by default (MySQL is also supported, with automatic migration when switching) and seamlessly integrates with the Vault economy system. Featuring full NBT data preservation, it allows administrators to bundle items into gift packages and distribute them via batch console commands—ideal for reward distribution and automated webstore integrations.

> **Update Checker**: When [HttpHub](https://github.com/clre20/HttpHub) is installed, update checks and admin join notices are handled centrally by HttpHub, so each plugin doesn't open its own connections and background threads.

## Features

* **Anti-Exploit & Safety Mechanisms**:
  * If a player disconnects unexpectedly, the server reloads, or an inventory GUI closes improperly during "Attachment Placement" or "Package Editing," all items are automatically returned to the player's inventory. If the inventory is full, items drop naturally at the player's location, preventing item loss and duplication glitches.
  * Read-only menus block Shift-clicks and dragging, so attachments can't be taken out by accident.
  * Before claiming, attachments are test-placed into a copy of the inventory (stackable space counts too); if they don't fit, the player is told how many items won't fit and nothing is half-claimed.
  * If saving the mail to the database fails, the attachments go back to the sender and the sending fee is refunded, so mail never shows as sent while the items are lost.
  * If the sender or claiming player is offline, or the plugin is shutting down, attachments that can't be saved to the database are kept in `recovery/<player UUID>/` and mailed back to that player after a minute and on the next start; the file is deleted once that succeeds.
* **NBT Package Template System**:
  * Administrators can open a 36-slot GUI in-game, arrange items containing custom NBT data (such as custom currencies, items with custom tags, or lore weapons), and save them as reusable templates.
  * Packages are stored in the `packs/` folder; names can use `/` for sub-folders (for example `vip/starter`, up to 3 levels). Each part may only contain letters, digits, `_` and `-`, so nothing can be saved outside `packs/`. Tab completion lists packages in sub-folders too.
  * Supports distributing saved package templates directly to multiple players using comma-separated player names via in-game or console commands.
* **Console Command Integration**:
  * Offers `consolesend` and `sendpack` commands that can be invoked via the server console, RCON, or external scripts to distribute mail and items automatically.
* **Admin Inspection & Audit GUI**:
  * Administrators can review the entire server's mail history. A built-in security lock mechanism requires unlocking before modifying mail contents, adjusting attachments, or permanently deleting emails.
  * Group mail (whole server, Discord-linked players, etc.) is merged into one chest in the admin menu; open it to see each copy. You can edit the content, replace attachments (for everyone or only for copies nobody has touched) and delete (everyone or only claimed copies) in one go; returned mail stays in the group, marked "Returned".
  * Group mail attachments are stored once in the database; a separate copy is stored only after a player claims it or an admin edits that copy, so the database doesn't multiply with player count.
* **Vault Economy Support**:
  * Optionally configure mail sending fees and attachment fees, complete with a fee confirmation interface when players compose mail.
  * The economy plugin's answer decides the charge: if it refuses (for example the balance was spent while confirming), the mail isn't sent and the attachments go back to the inventory.
* **Custom Sender Profiles**:
  * The sender display name for automated mail (such as reward packages or administrative mail) can be customized in `messages.yml` with color code support.
* **Automated Mail Cleanup**:
  * Periodically purges expired mail according to configured retention periods, with options to preserve or clear unread mail and mail with unclaimed attachments.
  * The inbox shows how many days each mail has left; when unclaimed attachments would be purged, players get an expiry reminder on login.
* **Scheduled Mail**: `/cmail schedule 2h Steve Event reward` — the mail appears in the inbox at the set time and online players are notified.
* **Drafts**: "Save as draft" in the send GUI stores the text and attachments; restore them later from `/cmail drafts`.
* **Block List**: after `/cmail block <player>` that player can no longer mail you (admins are exempt).
* **Message Limits**: mail text is capped at `message.max-length`; `&` color codes need `cmail.color` (OP by default) so players cannot send obfuscated or invisible text.
* **Admin Panel Upgrades**: filter (all / unclaimed / unread / returned / scheduled) and search (player name or keyword), plus an action log of attachment edits, deletions and mass mailings, pruned after the retention period.
* **DiscordLink Integration (`link_dc_player` / `online_link_dc_player`)**:
  * Specify `link_dc_player` as the recipient to broadcast mail to all players with linked Discord accounts simultaneously.
  * Specify `online_link_dc_player` to send only to Discord-linked players who are currently online (an upgraded `link_dc_player`, ideal for live event rewards).
  * The recipient list comes from DiscordLink's API first; only when DiscordLink isn't enabled is its SQLite database read in read-only mode (with MySQL, DiscordLink must be enabled).
  * Automatically detects the database location based on the `database.sqlite-file-name` setting in DiscordLink's `config.yml` (default: `plugins/DiscordLink/database.db`).
  * Supported by `send`, `sendpack`, and `consolesend` commands (all require the `cmail.admin` permission).

## Commands & Permissions

The primary command for this plugin is `/cmail`.

| Command | Description | Executor | Permission Node | Default |
| :--- | :--- | :--- | :--- | :--- |
| `/cmail` or `/cmail mail` | Open personal mailbox GUI | Player only | `cmail.use` | Everyone |
| `/cmail send <player\|all\|link_dc_player\|online_link_dc_player> <message>` | Compose mail and open attachment placement GUI (`all` for all players, `link_dc_player` for all Discord-linked players, `online_link_dc_player` for online Discord-linked players) | Player only | `all` / `link_dc_player` / `online_link_dc_player` require `cmail.admin` / Standard: `cmail.use` | Everyone |
| `/cmail help` | Display command help list | In-game / Console | `cmail.use` | Everyone |
| `/cmail schedule <time> <recipient> <message>` | Schedule a mail, time like `30m`, `2h`, `1d12h`, `2026-12-25_20:00` | Player only | `cmail.schedule` (all / Discord targets also need `cmail.admin`) | OP |
| `/cmail drafts` | Open the drafts box | Player only | `cmail.use` | Everyone |
| `/cmail block <player>` / `/cmail unblock <player>` | Block / unblock a sender | Player only | `cmail.use` | Everyone |
| `/cmail blocklist` | Open the block list (click to unblock) | Player only | `cmail.use` | Everyone |
| `/cmail logs` | Open the admin action log | Player only | `cmail.admin` | OP |
| `/cmail admin` | Open admin inspection GUI | Player only | `cmail.admin` | OP |
| `/cmail reload` | Reload `config.yml` and `messages.yml` | In-game / Console | `cmail.admin` | OP |
| `/cmail version` | Show version and check GitHub for updates | In-game / Console | `cmail.version` | OP |
| `/cmail savepack <package_name>` | Package inventory items into a gift template in-game (use `/` for sub-folders, e.g. `vip/starter`) | Player only | `cmail.admin` | OP |
| `/cmail sendpack <player1,player2...\|all\|link_dc_player\|online_link_dc_player> <package_name> <message>` | Send a package template to specified players, the entire server, or all Discord-linked players | In-game / Console | `cmail.admin` | OP |
| `/cmail consolesend <player1,player2...\|link_dc_player\|online_link_dc_player> <message> [MATERIAL:SLOT:AMOUNT]...` | Send specific items in designated slots to players via command | In-game / Console | Console unrestricted / `cmail.admin` | OP |

> Command Alias: `/mail` is an alias for `/cmail`.
>
> Recipient Keywords:
> * `all`: All players who have ever joined the server.
> * `link_dc_player`: All players currently linked via DiscordLink (requires DiscordLink installed; list is queried dynamically upon execution).
> * `online_link_dc_player`: Discord-linked players who are online at the time of sending.

## Usage Examples

### 1. Packaging and Sending Custom NBT Items
1. Place custom items into your hotbar, then run in-game:
   ```bash
   /cmail savepack cash_v1
   ```
2. Place the items into the first 27 slots of the GUI, then click the bottom-right corner to save and exit.
3. Send to specific players via console or in-game:
   ```bash
   cmail sendpack playerA,playerB cash_v1 Thank you for your support! Here is your reward package.
   ```
   To organize packages, use sub-folders, e.g. `/cmail savepack event/2026/cash_v1`, and send with the same name `event/2026/cash_v1`.
   Or send to all players across the server (requires `cmail.admin`, OP, or console):
   ```bash
   cmail sendpack all cash_v1 Thank you for your support, here is server-wide compensation!
   ```

### 2. Direct Item Distribution via Console
Send 64 diamonds to slot 4 and 16 gold ingots to slot 22 for a specific player from console:
```bash
cmail consolesend smart Event Reward DIAMOND:4:64 GOLD_INGOT:22:16
```

### 3. Sending to All Discord-Linked Players
Compose in-game and attach items (requires `cmail.admin`):
```bash
/cmail send link_dc_player Thank you for linking your Discord! Here is your linking reward.
```
Send a package template via console:
```bash
cmail sendpack link_dc_player cash_v1 Thank you for linking your Discord! Here is your linking reward.
```
Send raw items via console:
```bash
cmail consolesend link_dc_player Linking_Reward DIAMOND:0:5
```
* If the DiscordLink database cannot be located, a `link-dc-unavailable` message will trigger and log details to the console; the mail will not be sent.
* If no players are currently linked, a `link-dc-empty` notification will appear.
* Replace `link_dc_player` with `online_link_dc_player` to send only to online linked players; if none are online, an `online-link-dc-empty` notification will appear.
* Once delivered, any online recipients will receive an instant notification for new mail.

## Configuration

Every piece of display text (chat messages, menu titles, item names and lore, the sender name) is in `messages.yml` and can be edited; when upgrading from an old version, text in `config.yml` is moved there on the first start.

> **Auto-filled config**: on start or `/cmail reload`, keys missing from `config.yml` and `messages.yml` are added with their defaults and comments; existing values are never overwritten. `help-menu` keeps your custom content; only the outdated `/cmail sendall` line is changed to `/cmail send all`, and the `link_dc_player` / `online_link_dc_player` lines are added.

| Option | Description | Default |
| :--- | :--- | :--- |
| `update-checker.check-on-startup` / `notify-on-join` | Check for updates on startup / notify admins on join | `true` / `true` |
| `sounds.enabled` / `error` / `open-gui` | Sounds on/off, error sound, menu-open sound | `true` |
| `gui.*` | Materials for menu buttons and backgrounds | — |
| `cooldown.enabled` / `seconds` | Cooldown between sending mail | `true` / `10` |
| `economy.enabled` / `cost-send-mail` / `cost-per-attachment` | Sending fee (needs Vault), extra fee per attachment | `false` / `10.0` / `5.0` |
| `expiration.enabled` / `days` / `delete-unread` | Clean up expired mail, days to keep, also delete unread mail | `true` / `30` / `false` |
| `database.type` | `sqlite` or `mysql` (needs a restart; data is moved over automatically when switching) | `sqlite` |
| `database.sqlite-file` / `database.mysql.*` | SQLite file name / MySQL connection, table prefix, connection options | `mails.db` |

## Update Checks

* GitHub Releases is checked once in the background on start; the result is cached for 10 minutes, with no polling.
* Players with `cmail.version` are notified 3 seconds after joining when a new version is out.
* `update-checker.check-on-startup` and `update-checker.notify-on-join` in `config.yml` turn each part off.
* With HttpHub installed, HttpHub does the checks and notices instead, so nothing is duplicated.
