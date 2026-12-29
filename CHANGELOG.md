# UniChat 0.90.5 — 2026-12-29

### Added

* **WhatsApp voice calls.** Call one person from the chat's phone button. Incoming calls ring full-screen, also on the lock screen. Mute, speaker, call timer, and a notification to hang up. Bluetooth and wired headsets work, also when connected mid-call, and you can pick where the sound goes. Speaker echo is cancelled. Each call shows as a line in the chat: tap it to call back. Missed calls are notified. Video and group calls ring only on the phone.
* **Polls** on WhatsApp, Telegram and Signal: create, vote and end them.
* **Create and manage groups:** members, admins, name, description and photo. Share, reset and join invite links.
* **Archive and pin chats**, synced with WhatsApp and Telegram. Archived chats stay silent.
* **Settings screen** with theme, font size, voice message auto-play and notification privacy (hide the sender or the message text).
* **Voice messages show a waveform**, the one sent by WhatsApp, Telegram and Signal.
* **Music plays inside the chat** with its file name, length and caption, instead of showing as a file.
* **Your own stickers:** save, import and send them.
* **Sync the full history** of every chat on an account. Linking WhatsApp asks for the full history.
* **WhatsApp fills in messages missed** while offline.
* **WhatsApp channels:** load older posts, react to them and follow from a link. A Show channels switch is in the main menu.
* Text formatting: strikethrough, monospace, inline code and code blocks.
* Signal: mentions, view-once photos and videos, set and remove your profile photo, and a phone call option for the registration code.
* Telegram: view-once voice notes, animated stickers, "Find me by my number" privacy, and reactions from the chat's allowed set.
* Remove your profile photo on every service.
* Tap a sender's name in a group to open their profile, with a Message button.
* Tap the main title to jump to the next unread chat.
* Mute, Archive, Pin and Delete in the chat menu; Leave in group info.
* Cancel a message while it is still sending.
* Meta AI photo replies on WhatsApp show as images with their caption.
* Unknown WhatsApp messages show as "Unsupported message", and the phone is asked to send them again.
* Delete for me syncs with your other WhatsApp and Signal devices.

### Changed

* **Reactions are a row at the top of the message menu.** Tap yours again to remove it. Channel posts get a ✕ to remove your reaction.
* The message menu is only as wide as its items, and offers Delete for me / for everyone, Select, and Resend for failed messages.
* Group events (join, leave, add, admin, rename) show as centered gray lines naming who did it. Telegram service messages show real text.
* Received forwarded messages show "↪ Forwarded".
* Media is forwarded without uploading it again on WhatsApp, and from Telegram to Telegram.
* GIFs are sent to WhatsApp as videos.
* Each chat keeps its reply target after a restart.
* Tapping an old quote jumps to it even before the oldest saved message.
* Ending a poll or resetting an invite link asks first.
* Chats you can't post in are hidden from the forward list.
* WhatsApp and Signal files keep their caption.
* Signal edits and deletes are allowed for 24 hours.
* UniChat is now licensed under AGPL-3.0-or-later.

### Fixed

* **WhatsApp online and "last seen" status shows again.**
* **Lost WhatsApp messages are recovered:** messages are saved before being confirmed and replayed after a crash, and missing ones named by a reaction, reply or read receipt are fetched from the phone.
* The same message no longer notifies twice.
* Links are no longer cut at quotes.
* Signal documents show the file name, not the caption.
* WhatsApp music files keep their real extension.

# UniChat 0.72.3 — 2026-12-18

### Added

* **Voice message player bar** shows on top of the chat list and every chat while a voice message plays. It has play/pause, speed, close and progress. Tap the name to open the chat at that message. It stays up while the next voice messages auto-play.
* **Leave groups and unfollow channels** from the chat list or the chat menu, with an option to also delete the chat and its media. Works on WhatsApp, Telegram and Signal.
* **The chat list shows the latest reaction** as the preview when nothing newer happened, including your own. Reactions don't move the chat or mark it unread.

### Changed

* Forwarded messages no longer show a "Forwarded" header.
* Contact and group pictures update as soon as they change.

### Fixed

* Phone book rows no longer show another chat's picture sometimes.

# UniChat 0.67.1 — 2026-11-01

### Added

* **GIFs play inside the chat**, looping and muted, with a GIF label. Works on WhatsApp, Telegram and Signal. They are forwarded as GIFs, not videos.
* **WhatsApp channels show their names and pictures.** The message box is hidden where you can't post.
* **Group chats show when someone leaves or is removed.** These lines don't notify or mark the chat unread.
* Failed messages can be deleted.
* Pressing Enter in the forward screen sends to the selected chats.

### Changed

* Voice messages download as soon as they arrive.
* Typing and recording status shows more reliably, and clears as soon as the message arrives.
* Telegram media is kept when the sender deletes the message.
* Very wide or tall Telegram photos are sent as files when Telegram rejects them.
* Videos and files no longer open on their own after downloading.

### Fixed

* The chat list shows who really reacted instead of "You" for everyone.
* New messages now show while viewing a Telegram search result.
* Media no longer downloads again and again.
* Deleting and resending failed messages works properly.
* The download spinner no longer overlaps the cancel icon.

# UniChat 0.62.1 — 2026-10-02

### Added

* A message deleted by a contact stays in the chat, marked "Deleted", instead of disappearing. The text, the latest edit and any media are kept. Your own deleted messages still disappear. Works on WhatsApp, Telegram and Signal.
* A WhatsApp message that hasn't arrived yet shows as "Waiting for this message" instead of leaving a gap in the chat. It turns into the real message once it arrives.

### Changed

* The app is 2.4 MB smaller.
* Forwarding one message to several chats sends to all of them at once.
* Jumping to a quoted message is faster in long chats.
* Signal runs on a newer signalmeow and libsignal.

### Fixed

* A WhatsApp message that fails to decrypt is no longer lost. UniChat now also asks your own phone for it, like WhatsApp Web does.
* WhatsApp edits and deletes that come with older messages are no longer dropped, and a message deleted for everyone can't come back on a later sync.
* An older WhatsApp edit arriving late no longer replaces a newer one.
* A WhatsApp edit no longer reopens a deleted chat or shows a notification.
* "Sync all messages" no longer stops early.
* Chat exports now include edits and deletes.
* Messages that arrive while you search a chat now show up, and your place in the results is kept.
* Photos sent together on Telegram stay in the order you sent them, and no longer flicker while sending.
* Forwarding a photo and a text together keeps their order.
* Quoting a message you just forwarded works, instead of hanging on "syncing message…".
* Link preview pictures no longer vanish or reload every time you open a chat. If a picture can't be fetched, the preview shows just the text and tries again later.
* Sending several files to a Telegram chat no longer holds up a file sent to another chat right after.
* A forward batch can't get stuck for two minutes if you log out while it's sending.
* Upgrading from a very old build no longer crashes on start.

# UniChat 0.60.0 — 2026-09-13

### Added

* Files and videos now show as a row with a round download button, the file name and how big it is.
* While a file downloads, a ring fills around the button and the amount arrived is shown next to the name, like "4.0 MB / 503.2 MB".
* Tap the button while a file is downloading to stop it.
* Stopping a download keeps the ring and the amount on screen, so you can see how far it got — and they are still there after you close and reopen the app.
* WhatsApp and Telegram pictures that have not been downloaded yet now show the small preview the sender sent, instead of an empty grey box.
* Links you send to WhatsApp and Signal contacts now carry a preview card — title, description and image travel with the message, so the other side sees the same card you see.

### Changed

* Videos now look and work like every other file, with the same button, name, size and progress.
* Stopping a download takes effect straight away instead of hanging for a moment.
* Signal files show the same ring and numbers as WhatsApp and Telegram ones.
* A link preview is ready by the time you hit send, and one that fails to load is tried again later instead of being dropped.

### Fixed

* Forwarded messages show up in the chat at once and in the order you picked them, then go out one after the other, and keep their place when the server confirms them.
* A photo or video that is not on the phone yet is now fetched and forwarded in its place, instead of being left out of the batch.
* Files and videos received before this version now show their size as well.
* A Signal file sent without a caption shows its real name instead of just "File".

# UniChat 0.57.3 — 2026-09-07

### Added

* **Pick several chats at once on the main screen** — long-press to start, drag to pick a range, then mute, unmute or delete them together.
* **The forward and share list now shows avatars**, each with the ring that says which app the contact belongs to.

### Changed

* The chat list and the message list share the same selection code.
* Removed duplicated code (QR renderer, avatar loader, presence line, message sort order and more) and deleted dead code.
* Each protocol declares what it can do, instead of the app guessing from the id.
* Chat-list search is debounced, sender names are remembered per message, and a missing index was added for outgoing read receipts.
* Code comments that don't record a past bug are gone.

### Fixed

* The screen no longer lights up between two voice messages played at the ear, and stays off until you move the phone away.
* A voice message held at the ear now plays at the speed you chose, and keeps the call volume there.
* Deleting a message returns the chat to its old place in the list; a chat with no messages left stays where it is.

# UniChat 0.55.7 — 2026-09-03

### Added

* Telegram reactions that arrived while the app was closed now show up.
* Deleting a chat now deletes it on the server too (WhatsApp, Telegram, Signal); a chat deleted on another device disappears on UniChat as well.

### Changed

* Unchanged reactions are no longer rewritten.
* Chat-open refresh moved off the history thread, so scrolling up isn't blocked.

### Fixed

* Telegram supergroups/channels can't be deleted.
* Can't edit messages with video or photos.
* A voice note that failed to send can't be played.
* Contact search listed some Signal people twice.
* Forwarding used tap order, not chat order.
* A retried message lost its original time, and the chat list showed the wrong one.
* Only your own messages pulled the chat to the bottom; now any new one does.
* Opening a chat didn't always re-read the newest messages.

# UniChat 0.50.9 — 2026-08-31

### Added

* **The app speaks 11 more languages**: Portuguese (Brazil), Spanish, Russian, German, Italian, French, Ukrainian, Turkish, Polish, Dutch and Chinese (Simplified). Dates, clock times and counts follow the language you pick.
* **Signal read receipts**: a message read by the other side now shows the double tick, and a voice note they played is marked as played.
* **Messages show up the moment you send them**. If the deliver fails, a red exclamation mark in the corner of the message will appear, and the app will keep retrying on its own ten times. Tap the exclamation mark to manually retry.
* **Reading a Signal chat on another device now marks it as read in UniChat too**.
* **Chats open at the first unread message**, instead of at the very bottom.

### Changed

* Opening a chat with a lot of unread messages is no longer slow.
* Signal read receipts are sent in batches instead of one call per message.
* The app ships only the languages it supports, instead of the ~70 that came bundled with Android's UI library.

### Fixed

* Chats reopen where you left off even if the app is killed.
* Reconnecting WhatsApp unmuted every Signal chat.
* A Signal account could be left unusable when the main device unlinked it.
* Telegram mutes were never cleared, and moves to the archive were missed.
* Telegram was writing message text and contact details into the phone's system log.
* Telegram voice notes kept the unplayed dot after being listened to elsewhere.
* Deleted chats came back.
* Read receipts landed on the wrong message.
* New messages vanished while the list was still updating.
* An arriving message scrolled the chat away from what you were reading.
* Closing the search moved the chat somewhere else.
* A search hit on top of a link was unreadable.
* Tapping a quote did not jump to the quoted message properly.
* The mic kept recording the voice message when a call took over.
* Old notification lines showed up after relinking an account.
* Images and avatars stayed blank after a failed decode.
* Logging out of WhatsApp wiped Telegram and Signal state with it.
* The login screen now says when a QR code can't work.
* Shared files are sent with the right file type.
* Several crashes from work running on the wrong thread.

# UniChat 0.46.16 — 2026-08-28

Free lightweight native Android client for Telegram, Signal and WhatsApp. Link one account or all three: their chats share one list, one local database and the same screens, with a different accent color for each.

* Text, photos, videos, voice messages, documents, stickers, locations and contacts
* Reply, react, copy, edit, delete, save to Downloads, etc
* Search chats and messages, link previews, photo viewer with zoom
* Notifications per chat, presence and typing, per-account privacy settings
* Light and dark themes (true black for OLED), adjustable font size
* No ads, no telemetry
