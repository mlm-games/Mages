## v5.6.3

- text reactions (#231)


## v5.6.2

- revert icon change logic, is very buggy and causes launcher edited labels to reset (fdroid manifest repro failure too)


## v5.6.1

- move the low contrast dimming to another setting (for oled theme)


## v5.6.0

- change amoled (icon) colors to be more amoled screen friendly / prevent burnin
- profile banner (#227)
- media screen pagination chains loads
- media screen pagination (#226)
- Wrap plain wasm results
- Return thread unread counts without a result
- animated emoji reactions now animate in timeline ui
- Keep desktop location on by default
- Pass the animated flag for pack image thumbnails
- Make desktop location optional
- Style the day divider as a chip


## v5.5.9

- few qol toggles, and rm duplicate room info button (#221 #130)
- explicit bio field in settings screen (#222)


## v5.5.8

- Fix offline app open regression and add a Back button in Bubbles TopBar (else can't be closed in fullscreen view)


## v5.5.7

- open and download web attachments via blob URLs
- don't swallow back for minimized or external call
- show bubble shortcut on supported android
- Show reactions on location messages


## v5.5.6

- keep bubbled notifications suppressed
- enter pip on completed back gesture
- add open in bubble shortcut
- handle predictive back in call activity
- fix emote ranking compile error
- fix sticker search review issues
- support substring matches for stickers and allow searching in sticker picker
- move devices below actions
- Hide QR login when server lacks rendezvous
- trim rename feedback text
- drop rename dialog hint
- restore model name for pushers
- show devices in room info, and make newer logins use a random id instead of the device name (harder to indentify, but can't have a toggle for this)
- Bound e2ee init wait on web login
- Fix summary tap and sync notification spam
- bubble loader centering fix


## v5.5.5

- Fix setting card anim to properly use the aosp predictive back anim


## v5.5.4

- Update Matrix SDK revision


## v5.5.3

- Update Matrix SDK revision


## v5.5.2

- No user-facing changes were mentioned since previous release


## v5.5.1

- Previous release desktop build failure fix


## v5.5.0

- Bump sdk to 0.20 and add send later functionality (long press send on supported homeservers)
- fix member permission display
- Revert "chore: default shift enter send mode"


## v5.4.10

- No user-facing changes were mentioned since previous release


## v5.4.9

- No user-facing changes were mentioned since previous release


## v5.4.8

- No user-facing changes were mentioned since previous release


## v5.4.7

- slash commands support
- make enter to send, and split pane be true by default
- m.emote rendering fix


## v5.4.6

- slash commands support
- make enter to send, and split pane be true by default
- m.emote rendering fix


## v5.4.5

- No user-facing changes were mentioned since previous release


## v5.4.4

- fix thread deeplinks
- add an option to show unread indicators for threads
- threads drafts parity and notification fixes
- add an option to hide the thread count (hidden by default)
- fix: close chats whose room membership is gone


## v5.4.3

- fix: thread timeline
- colored avatar bgs (#209)
- tap to expand sender names (#208)


## v5.4.2

- fix duplicate timeline builds (#201)
- fix own receipt timeline source (#201)
- fix timeline follow and read marker (#201)
- fix long display name overflow (#208)
- fix the space join view issue


## v5.4.1

- fix media previews translations
- Fix outdated translations
- Replace the SeenBy indicator with Element-style read reciepts UI (#202)
- matrix link parsing and space invite flow fix
- Add a join room preview screen (shown before joining rooms or spaces)
- refactor: drop dead room list heroes field


## v5.4.0

- feat: use material symbols for icons
- feat: call timeline entry type and decline state
- fix: answer calls from lock screen
- apply reduce motion to bubble chat
- add reduce motion setting
- fix near bottom detection
- measure outgoing payload for size guard
- add translations
- handle oversized and long messages
- add a gap between media and caption
- keep the timestamp on the bubble edge
- align the non-caption text back
- fix: wasm room visibility lock
- fix: avatar initials size
- fix: keep bubbles when a room opens (#147)


## v5.3.10

- feat: add Google Sans Flex font option (#200)
- fix: opt-in sticker and live location notifications (#199)


## v5.3.9

- No user-facing changes were mentioned since previous release


## v5.3.8

- fix: reaction loading
- fix: mention ranking
- feat: reactors in message info
- fix: mentions in large rooms
- fix: mention pills
- fix: pure black contrast (#198)


## v5.3.7

- fix: strip reply fallback (#196)
- fix: strip reply fallback


## v5.3.6

- fix: recover failed restore
- fix: retry failed session restore
- fix: retry session restore
- fix: leave space and rooms
- feat: cancel sending
- fix: clear caption after send
- fix: blockquote formatting
- fix: missing resource imports
- fix: missing resource import
- fix: animated viewer sizing
- fix: avatar view and replace
- feat: animate gif attachments
- fix: atomic thumbnail cache writes


## v5.3.5

- fix: atomic thumbnail cache writes


## v5.3.4

- fix: media cache collisions


## v5.3.3

- feat: animated pack previews
- fix: html table rows


## v5.3.2

- fix: media preview fallback
- fix: grouping and media bounds
- fix: timeline grouping and room upgrades
- fix: reaction preview signature
- fix: timeline media sizing
- fix: message search paging
- feat: space unread badges
- feat: in-app avatar viewer
- feat: double tap reaction picker
- fix: trace unknown m.room.message msgtype
- prevent wrong image on thumbnail reload (#190)
- fix: qr login


## v5.3.1

- No user-facing changes were mentioned since previous release


## v5.3.0

- fix: joining spaces
- fix: tgs picking
- fix: open space children
- fix: joining spaces
- feat: support tgs stickers
- feat: import pack zips on web
- fix: forward stickers on web
- fix: send stickers on web
- feat: image previews in room list
- feat: manage cached media
- fix: show stickers with media previews off
- fix: keep image pack toggle state
- Second pack creation regression fix
- fix: register missing nav routes
- fix: select messages by tapping bubbles
- feat: custom quick reactions


## v5.2.8

- No user-facing changes were mentioned since previous release


## v5.2.7

- search room padding
- let the non "Show" area of a image timeline item be clickable to view the image without having to download the img
- remove the unread badge next to the rooms title


## v5.2.6

- actually fix call audio route switching (for prev. rel)
- hide low. prio by default from unread counter(#178)


## v5.2.5

- rounded focus borders
- fix media clickables with downloaded previews being off (#177)


## v5.2.4

- fix call audio routing and call type handling


## v5.2.3

- No user-facing changes were mentioned since previous release


## v5.2.2

- verified badges, double tap action setting and per-chat wallpaper options
- Add containerised setup for web version


## v5.2.1

- verified badges, double tap action setting and per-chat wallpaper options
- Add containerised setup for web version


## v5.2.0

- feat: chat wallpaper


## v5.1.6

- feat: bookmarks, draft preview and 24h clock


## v5.1.5

- account switch crash hotfix
- fix: render markdown lists in timeline bodies


## v5.1.4

- Add opt-in option for split panes
- Timeline, composer and desktop window options
- Unread sorting and silent count badge options
- Favourites room list filter
- Content max width settings
- Configurable message swipe actions
- Linux mobile specific options (ui scale and drag to scroll)
- A way to override media preview setting in Images menu (#158)
- Don't crash on probe failures


## v5.1.3

- don't depend on layout size for pagination (#156)


## v5.1.2

- space sections (#155)
- fix wrong padding for the image pack X button


## v5.1.1

- : opens emotes picker too now
- Basic image viewer
- stale moderatioin removal
- fix user char escapes in pill


## v5.1.0

- Prev. release fixes and new swipe settings for rooms
- fix: Change Discover to a more descriptiv title and hint (#135)


## v5.0.4

- fix :emote: display (not send)


## v5.0.3

- No user-facing changes were mentioned since previous release


## v5.0.2

- banned members now show up in members list now
- wire long press menu for location events
- add an option to hide spaces' rooms in room list
- feat: Add issue template forms
- add image packs emotes and reactions
- fix: pass the property name to addValueTransform
- desktop deeplinks
- Add an option to how space avatars in rooms next to their name
- fix new room creation in spaces
- Make the RoomScreen's top title bar clickable (#130)
- fix(ci): exclude scoped conventional commits
- poll and create sheet
- better reply previews
- fix non-text (like polls) notifications falling back to "New Event"
- wire attachment retry
- hide edit action for stickers
- Add translations


## v5.0.1

- banned members now show up in members list now
- wire long press menu for location events
- add an option to hide spaces' rooms in room list
- feat: Add issue template forms
- add image packs emotes and reactions
- fix: pass the property name to addValueTransform
- desktop deeplinks
- Add an option to how space avatars in rooms next to their name
- fix new room creation in spaces
- Make the RoomScreen's top title bar clickable (#130)
- fix(ci): exclude scoped conventional commits
- poll and create sheet
- better reply previews
- fix non-text (like polls) notifications falling back to "New Event"
- wire attachment retry
- hide edit action for stickers
- Add translations


## v5.0.0

- add an option to hide spaces' rooms in room list
- feat: Add issue template forms
- add image packs emotes and reactions
- fix: pass the property name to addValueTransform
- desktop deeplinks
- Add an option to how space avatars in rooms next to their name
- fix new room creation in spaces
- Make the RoomScreen's top title bar clickable (#130)
- fix(ci): exclude scoped conventional commits
- poll and create sheet
- better reply previews
- fix non-text (like polls) notifications falling back to "New Event"
- wire attachment retry
- hide edit action for stickers
- Add translations


## v4.11.9

- fix the attachment send issue
- Space Settings expansion
- actually wire notification preview setting on all platforms


## v4.11.8

- Space Settings expansion
- actually wire notification preview setting on all platforms


## v4.11.7

- No user-facing changes were mentioned since previous release


## v4.11.6

- fix the rustls-platform-verifier issue (adapt from retorrent)
- bump element call to 0.26
- bump sdk to 0.19
- liveloc: add a button to center on current location
- Fix fdroid build


## v4.11.5

- bump element call to 0.26
- bump sdk to 0.19
- liveloc: add a button to center on current location
- Fix fdroid build


## v4.11.4

- make the caller ui dismiss on its own (when the call is picked elsewhere or cut on the other side)
- setting enums now display formatted


## v4.11.3

- make the caller ui dismiss on its own (when the call is picked elsewhere or cut on the other side)
- setting enums now display formatted


## v4.11.2

- make the caller ui dismiss on its own (when the call is picked elsewhere or cut on the other side)
- setting enums now display formatted


## v4.11.1

- build(flake): use android version from release file
- fix filemname being discarded on forward
- cache room states
- Cancel the call notification when the call has been declined
- build(flake): init for devshell


## v4.11.0

- cache room states
- Cancel the call notification when the call has been declined


## v4.10.5

- Cancel the call notification when the call has been declined


## v4.10.4

- call notif improvements
- fix the typing indicator not appearing
- move the sync indicator to ( surrond, or just appear) around the avatar


## v4.10.3

- fix dual padding being applied on android, and add thread screen ime padding
- fix #71


## v4.10.2

- fix #71


## v4.10.1

- move UnifiedPush initialisation off from the main thread
- Revert "chore: switch to composenativetray"
- cchore: flatpak cam flag
- oled theme missed tokens (for chat bubbles)


## v4.10.0

- Add Pure Black theme for OLED screens
- Add settings to configure App lock


## v4.9.13




## v4.9.12

- fix the "Jump to Bottom" being inverted in behavoir


## v4.9.11




## v4.9.10




## v4.9.9

- Desktop LiveLoc viewer


## v4.9.8




## v4.9.7




## v4.9.6

- ACCESS_LOCAL_NETWORK permission impl. (for android 17)


## v4.9.5

- do not block-wait for the pagination of first 20 messages (for mid-load internet issues)


## v4.9.4




## v4.9.3




## v4.9.2

- Dismiss notifications if read on another client
- fix minimize-to-tray (not notifying previously when autostarted) on desktop


## v4.9.1

- Map timeline view and update interval setting similar to element-x
- Tapping on the live location message item now navigates to the map viewer
- call vibrations, and ring


## v4.8.6

- remove unused parts
- Rooms: Show unread messages and notified with the unread filter, and add a setting to only show notified


## v4.8.5




## v4.8.4

- Do not show grandchildren on the first nav space entry (#109)
- desktop: remove duplicate sender name for grps
- bump sdk to 0.18.0
- Add a toggle to share encrypted history with invited users (true by default)


## v4.8.3

- do not normalise homserver urls (#105)
- Wire read receipts directly via the sdk


## v4.8.2

- Show multiple notifications from a room at once
- rem duplicate grp name in notifications
- Linux unifiedpush support


## v4.8.1

- Do not highlight voice button
- show outgoing for all sent messages
- fix timeline being reset when multiple messages were sent


## v4.7.5

- support http or socks proxies (#86)


## v4.7.4

- Remove extra backfill pagination logic (#102)


## v4.7.3




## v4.7.2

- Improve reactions avatar UI
- fix reply not taking full message width


## v4.7.1

- Update release notes for v4.6.5
- show avatars of users who reacted
- Move reaction chips closer
- Compact spacing for timestamp (#82)


## v4.6.5

- show avatars of users who reacted
- Move reaction chips closer
- Compact spacing for timestamp (#82)


## v4.6.4

- Fix filename being shown as caption (prev. release fix)
- refresh seen by when sending a new message


## v4.6.3

- Do not fallback to body as filename for media (#98), and show the caption below
- Auto paginate when scrolling to the top


## v4.6.2

- Update release notes for v4.6.1
- Add long press menu to mark rooms as read, or set room flags (#94)
- live loc fix
- resolve space avatars (#92)
- bump target sdk to 37, and other lib vers
- bump agp and element-call vers to 9.2.0 and 0.19.2 respectively
- strip out <body> and <p> tags when sending markdown messages (#81)


## v4.6.1

- Add long press menu to mark rooms as read, or set room flags (#94)
- live loc fix
- resolve space avatars (#92)
- bump target sdk to 37, and other lib vers
- bump agp and element-call vers to 9.2.0 and 0.19.2 respectively
- strip out <body> and <p> tags when sending markdown messages (#81)


## v4.5.7

- reduce the padding around floating date chip
- Increase message bubble's max horiz. size
- fix message grouping for username
- fix audio crash


## v4.5.6

- bump vers


## v4.5.5

- Handle newline like most other chatting apps (#84)


## v4.5.4

- Fix android voice message play logic
- Update release notes for v4.5.3


## v4.5.3




## v4.5.2

- fix formatted body not being sent
- Update release notes for v4.5.1
- Turn off bubble animations by default, and use immediate mode rendering in the markdown library (#78)
- Update release notes for v4.4.7
- Do not let the leave be clicked again, while the room is being left (#83)
- cancel the notification after it has been clicked
- experimental: audio handling
- Add raw json display of a message to Message Info sheet


## v4.5.1

- Turn off bubble animations by default, and use immediate mode rendering in the markdown library (#78)
- Update release notes for v4.4.7
- Do not let the leave be clicked again, while the room is being left (#83)
- cancel the notification after it has been clicked
- experimental: audio handling
- Add raw json display of a message to Message Info sheet


## v4.4.7

- Do not let the leave be clicked again, while the room is being left (#83)
- cancel the notification after it has been clicked
- experimental: audio handling
- Add raw json display of a message to Message Info sheet


## v4.4.6

- Remove the padding for bubbles, when displaying avatars
- Use system theme, as the default theme
- Android: fix Bubbles getting cancelled on opening a notification (fix #76, #73)
- Android: fix Oauth (#56)
- actually fix "timeline" issue


## v4.4.5

- android: Remove the room name from grp notifications
- Android: Always capitalise first letter, and fix "Timeline" being shown as "go5" on release builds
- Add home screen shortcuts support


## v4.4.4

- Update release notes for v4.4.3
- use m3 timepicker component for quiet time setting


## v4.4.3

- use m3 timepicker component for quiet time setting


## v4.4.2

- fix reaction notifications not being marked as read on android
- basic stickers display and "send sticker from image" option (no image packs support) (#67)
- Notification push rules UI


## v4.4.1

- Set retain state to true for markdown text bubble anim is turned off
- Revert "chore: set retain state to true for markdown text bubble anim is turned off"
- Improve attachments by showing its name (and type) in attachment ui, and hide filenames for images and videos
- voice call audio wiring fix
- improve media gallery pagination
- Fix pinned message banner (attach to the bottom of the topbar)
- add more types to timeline messages hide options (including deleted messages)
- Refactor message and room actions to only show if they are actionable (except for delete)


## v4.3.6

- Switching accounts clears previous cached recovery UI state (#68)
- Hide left public rooms in UI (#69)
- Add settings to hide few types of system timeline events
- add email and phone number options for password login
- Expose dynamic theme options to bubbles


## v4.3.5

- Fix client id not being properly saved (might need to relogin)
- add the deleted toolchain resolver
- make the sso and login wait for e2ee tasks before logging in
- show a silent notification if the notif is not noisy instead of discarding
- hide dup. circular indicator for unread messages
- Change other Linear and Circular indicators to m3e wavy components


## v4.3.4

- hide dup. circular indicator for unread messages
- Change other Linear and Circular indicators to m3e wavy components


## v4.3.3

- Add more details to message info sheet
- add multi-room share functionality
- Add ability to select multiple rooms when forwarding messages
- improve Seen by chip alignment for groups


## v4.3.2

- Add floating timeline date display
- Android: Select the correct audio device based on call method (#60)
- Add a toggle for bubble appearance animations
- fix android crash when trying to call


## v4.2.3

- show calls in previews
- Improve attachment progress anim
- Add language setting (to switch without switching the default lang.)
- change secondary color to be slighly less greyish
- fix: settings "calls" section shown as a "privacy" section
- fix ' strings translation


## v4.2.2

- add location permission request logic


## v4.2.1

- Do not consider system messages for read events (#55)
- Render mentions as bold links
- @Mentions support
- Show avatars toggle (#54)
- Live location impl. (android only)
- test: override OAuth for android
- Bump few dependencies' versions


## v4.1.2

- Unread FAB, and scroll to last unread on opening a room (#50)
- Add Unread count to filter chip in Rooms
- fallback to global avatars if local names aren't present


## v4.1.1

- try forcing the redirects be ipv4 addrs (#41)
- Show a return action, after clicking a reply (#50)
- Only ask for call perms, when making a call


## v4.0.2

- Move "This Device" down in DevicesTab, and try fixing UnifiedPush again
- UI: make "This device" text not autowrap


## v4.0.1

- Show the actual error message for few fails
- Add copy action to snackbar (for errors)
- Filter server or state messages to display them in a different way
- Option to change recovery key, and turn off key storage
- make filter chips row scrollable
- [BREAKING] Bump matrix-rust-sdk to latest main, and add dm voice calling support
- Improve status indicators, and make "seen by" clickable
- Revert tap to open color change (cause of bad text contrast)
- Hide predecessor room banner
- bump rust toolchain version, and element-call version


## v3.2.2

- Hide predecessor room banner
- bump rust toolchain version, and element-call version


## v3.2.1

- Login screen refactor
- add thread fallback (for non replies, replies was already present)
- Initial recovery key generation impl (experimental) (#47)
- Add manage account button for homeservers that support oidc (#47)
- Move invite screen to a filter in room screen
- implement direct user lookup in discover, while removing suggested people
- Invite event formatting (#46)


## v3.1.3

- Android: prevent the distributor popup from appearing when there are no options to choose from


## v3.1.2

- Add native OAuth login support
- Fix typo in license section of README.md


## v3.1.1

- multiple attachments, native file pickers on jvm, and an camera option
- ctrl + V can now paste multiple files instead of just one
- make message actions sheet scrollable


## v3.0.2

- make textlinks and md headings also react to the font size setting


## v3.0.1

- add the foss embedded distributor for notifications without a fcm client
- Improve search screen UI
- Fix font size not changing for messages (#44)
- add sound once per room option
- improve reply, and edit banner
- Reactions are now handled in message events
- desktop: show avatar/fp if present
- Add filtering based on groups and DMs
- Add a message info action to check seen by entries
- condense message bubble spacers, and have reactions closer to the message
- shrink images to look like other chat clients
- Move members listing dropdown button to room info screen
- Another room info screen overhaul
- Room info screen avatar, spaces avatar, member listing, and leave button
- Add swipe to reply, and the ability to click a reply to go to the message that was replied to.
- Add emojis sheet to have curated emojis (like other clients), and app icon badges
- Store draft messages, and other misc stuff
- Have an option to change the default unifiedPush provider
- Add enter handling (shift + enter now sends message by default, togglable in settings)
- do not hide the status bar (#40)


## v2.7.2

- Add ctrl + V support for desktop
- Add clipboard handling (attachment sheet has an extra button for pastables)
- better url handling for desktop notifications, and media gallery links
- Fix room info dropdowns not being aligned to the location, and use better room join rule display names


## v2.7.1

- Add ctrl + V support for desktop
- Add clipboard handling (attachment sheet has an extra button for pastables)
- better url handling for desktop notifications, and media gallery links
- Fix room info dropdowns not being aligned to the location, and use better room join rule display names


## v2.6.4




## v2.6.3

- Android: Try forwarding avatar to call screen
- Add start menu icons for Windows and MacOS
- Add power levels, and perms management to room info screen (initial)
- Add an option to set room alias when creating a room
- fix replies taking full width


## v2.6.2

- Update release notes for v2.6.1
- Add start menu icons for Windows and MacOS
- Add power levels, and perms management to room info screen (initial)
- Add an option to set room alias when creating a room
- move actually to 1.10.0
- fix replies taking full width


## v2.6.1

- Add start menu icons for Windows and MacOS
- Add power levels, and perms management to room info screen (initial)
- Add an option to set room alias when creating a room
- move actually to 1.10.0
- fix replies taking full width


## v2.5.2

- (Android) pass a diff. color to markdown text for better monochrome contrast
- Fix no results string
- Fix no rooms match string


## v2.5.1

- fix thread replies again
- Let message bubbles take 80% of available width
- Use the Material 3 Expressive theme
- Initial translation handling (es)


## v2.4.6

- rem legacy packaging, and update ndk ver (test fdroid build)
- bump from rc-02 to rel. for M. Compose


## v2.4.5

- Improve room info screen
- Make media gallery auto paginate for all 4 tabs (remove load more)


## v2.4.4

- hide option to change title and topic if power levels are low
- Resolve room names in spaces (lazy)


## v2.4.3

- avatar handling for spaces
- try fixing flathub screen share (and cam)
- Add View all option for pinned messages


## v2.4.2

- Add "Report content" and Pins support
- Shift flathub builds locally
- update media and files screen to seperate by month, show "load more" in empty rooms, add avatar for space detail screen, and other misc changes
- fix vendored tarball
- update vendor tarball yml
- bump back to 21 (for fdroid deb. migration)
- Update create-vendored-tarball workflow


## v2.3.7

- Clarify Android and Linux build availability in README
- add vendoring yml
- remove duplicate "Add space" button, when no spaces exist


## v2.3.6

- reduce the pagination load to 20 (from 50) messages at a time
- fix duplicate notifications on Desktop


## v2.3.5

- version info embedding for desktop AppImages
- Reduce monochrome icon size slightly
- Add an option to disable media preview thumbnails (can be used for saving mobile data)


## v2.3.4

- Update readme license from GNU GPL v3 to GNU AGPL v3
- Revise README for clarity and feature updates


## v2.3.3

- Add nav bars padding (#31)
- try fix windows build lib not being copied
- Update README.md
- Update README.md
- upgrade to agp 9.0.0


## v2.3.2

- Add back mono icon
- Add version trackers


## v2.3.1

- Update build.gradle.kts
- Desktop: Indicator for calls on first download
- Fix the input / resize issue with jcef windows (jcef call issue fixed)


## v2.2.1

- fix clearing of events after ending a call
- Fix back pagination to only consider visible events


## v2.1.4

- Update release notes for v2.1.3
- Back minimizes call instead of navigating back
- Fix webview not being destroyed on android


## v2.1.3

- Back minimizes call instead of navigating back
- Fix webview not being destroyed on android


## v2.1.2

- Do not show call notification by default
- Add resize handler for minimized call overlay
- Fix call notification deep link
- fix intent scheme logic for links
- Notifications consistenancy improvements
- Decrease icon's roundedness, and improve timeline caching (account-specific)
- Add dynamic colors option (Android 12+ only)
- Do not show the room name in notifications for dm rooms (revert)
- Working element calls, on android (theming and minimize action needs to be wired)


## v2.1.1

- Fix go back logic for adding an account, change security icon to settigns icon, and remove unused logic from security screen)
- Hide start in tray on Android (fix #26)
- Hide start in tray on Android (fix #26)
- Update release notes for v2.0.4
- Make verification flows global, and fix them for android
- Resolve homeservers (#22)
- Remove depinfo (migr miss)


## v2.0.4

- Make verification flows global, and fix them for android
- Resolve homeservers (#22)
- Remove depinfo (migr miss)


## v2.0.3

- Fix markdown colors for `` text, and also make the surface dark for loading bg
- Switch logout button to show logout icon, show options when added


## v2.0.2

- Android Multi account related fixes, remove AppCtx and MatrixProvider classes (might not be necessary now) for android
- Update release notes for v2.0.1
- Breaking change, bump major ver (may need to relogin)
- Add multi login support
- Dark theme by default
- fix the body_path for release notes, and remove extra step
- Login screen adjusts for keyboard padding (fix #18)
- Use DayNight instead of Light for AppCompat (#16)
- Update io.github.mlm_games.mages.metainfo.xml


## v2.0.1

- Breaking change, bump major ver (may need to relogin)
- Add multi login support
- Dark theme by default
- fix the body_path for release notes, and remove extra step
- Login screen adjusts for keyboard padding (fix #18)
- Use DayNight instead of Light for AppCompat (#16)
- Update io.github.mlm_games.mages.metainfo.xml


# Changelog

## v1.3.2

- Update release-android.yml
- Update release-android.yml
- Allow direct # paths in discovery (#21)
- try calling all tasks (in yml
- Revert "Trial fix for desktop"

