#![recursion_limit = "256"]

use futures_util::StreamExt;
use js_int::UInt;
use matrix_sdk::live_locations_observer::LiveLocationShare;
use matrix_sdk::ruma::events::rtc::notification::CallIntent;
use matrix_sdk::utils::UrlOrQuery;

use matrix_sdk::authentication::oauth::registration::language_tags::LanguageTag;
use matrix_sdk::authentication::oauth::registration::{
    ApplicationType, ClientMetadata, Localized, OAuthGrantType,
};
use matrix_sdk::config::RequestConfig;
use matrix_sdk::reqwest::Url;
use matrix_sdk::sliding_sync::VersionBuilder;
use matrix_sdk::ruma::events::{AnySyncMessageLikeEvent, AnySyncStateEvent, AnySyncTimelineEvent};
use matrix_sdk::ruma::room_version_rules::RoomVersionRules;
use matrix_sdk::ruma::serde::Raw;
#[cfg(not(target_family = "wasm"))]
use matrix_sdk::search_index::SearchIndexStoreKind;
use matrix_sdk::sleep::sleep;
#[cfg(not(target_family = "wasm"))]
use matrix_sdk::utils::local_server::LocalServerBuilder;
#[cfg(not(target_family = "wasm"))]
use matrix_sdk::utils::local_server::LocalServerIpAddress;
use matrix_sdk::widget::{VirtualElementCallWidgetConfig, VirtualElementCallWidgetProperties};
use matrix_sdk_ui::notification_client::NotificationItem;
use matrix_sdk_ui::timeline::default_event_filter;
use matrix_sdk_ui::{
    eyeball_im::Vector,
    timeline::{TimelineDetails, TimelineEventItemId},
};
use mime::Mime;
use once_cell::sync::Lazy;
use std::sync::atomic::{AtomicBool, AtomicUsize};
use std::{
    collections::HashMap,
    path::PathBuf,
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use tokio::runtime::Runtime;
use tracing::{info, trace, warn};
use uniffi::{Object, export, setup_scaffolding};

#[cfg(target_os = "android")]
mod android_tls;
#[cfg(any(target_os = "linux", target_os = "macos", target_os = "windows"))]
mod audio;
mod auto_download;
mod core;
#[cfg(all(
    feature = "desktop-location",
    any(target_os = "linux", target_os = "macos", target_os = "windows")
))]
mod desktop_location;
mod errors;
mod image_packs;
mod macros;
mod observe;
mod platform;
#[cfg(not(target_family = "wasm"))]
mod qr_login;
mod sections;
mod types;
mod verification_flow;
mod video_meta;
#[cfg(target_family = "wasm")]
mod wasm_bridge;

pub use core::{CoreClient, TimelineManager};
pub use types::*;

use errors::{IntoFfi, OptionFfi, ffi_err};
use macros::*;

#[cfg(not(target_family = "wasm"))]
use matrix_sdk::ruma::OwnedUserId;
use matrix_sdk::{
    Client as SdkClient, Room, SessionMeta, SessionTokens, ThreadingSupport,
    authentication::matrix::MatrixSession,
    authentication::oauth::{ClientId, OAuthSession, UserSession},
    media::{MediaFormat, MediaRequestParameters, MediaRetentionPolicy},
    ruma::{
        api::client::push::{Pusher, PusherIds, PusherInit, PusherKind},
        events::room::{EncryptedFile, MediaSource},
        push::HttpPusherData,
    },
};
use matrix_sdk::{
    encryption::BackupDownloadStrategy,
    ruma::{OwnedEventId, OwnedMxcUri, OwnedRoomId, RoomId},
};
use matrix_sdk::{encryption::EncryptionSettings, ruma};
use matrix_sdk_base::event_cache::store::{DynEventCacheStore, EventCacheStoreLockState};
use matrix_sdk_ui::{
    eyeball_im::VectorDiff,
    notification_client::{
        NotificationClient, NotificationEvent, NotificationProcessSetup, NotificationStatus,
    },
    room_list_service::filters,
    sync_service::State,
    timeline::{
        EventSendState, EventTimelineItem, MsgLikeContent, MsgLikeKind, RoomExt as _, Timeline,
        TimelineItem, TimelineItemContent,
    },
};

use matrix_sdk::ruma::events::poll::{
    start::PollKind as RumaPollKind,
    unstable_start::{
        NewUnstablePollStartEventContent, UnstablePollAnswer, UnstablePollAnswers,
        UnstablePollStartContentBlock,
    },
};
use matrix_sdk::widget::{
    Capabilities, CapabilitiesProvider, ClientProperties, Intent as WidgetIntent, WidgetDriver,
    WidgetDriverHandle, WidgetSettings,
};
use std::panic::{AssertUnwindSafe, catch_unwind};

setup_scaffolding!();

const ROOM_LIST_PAGE_SIZE: usize = 20;
const ROOM_LIST_PRELOAD_PAGES: usize = 3;
const ROOM_LIST_PAGINATION_THRESHOLD: usize = ROOM_LIST_PAGE_SIZE * 3;

type RoomListController = matrix_sdk_ui::room_list_service::RoomListDynamicEntriesController;

fn room_list_preload_pages(controller: &RoomListController) {
    for _ in 0..ROOM_LIST_PRELOAD_PAGES {
        controller.add_one_page();
    }
}

fn room_list_set_filter(controller: &RoomListController, unread_only: bool) {
    controller.reset_to_one_page();
    if unread_only {
        let unread_filter: filters::BoxedFilterFn = Box::new(
            |room: &matrix_sdk_ui::room_list_service::RoomListItem| -> bool {
                let receipts = room.read_receipts();
                receipts.num_unread > 0 || room.is_marked_unread()
            },
        );
        controller.set_filter(Box::new(filters::new_filter_all(vec![
            Box::new(filters::new_filter_non_left()),
            unread_filter,
        ])));
    } else {
        controller.set_filter(Box::new(filters::new_filter_non_left()));
    }
    room_list_preload_pages(controller);
}

fn room_list_maybe_paginate(
    controller: &RoomListController,
    items_len: usize,
    last_range: Option<&(Vec<u64>, usize)>,
) {
    let Some((range, threshold)) = last_range else {
        return;
    };
    let Some(&position) = range.last() else {
        return;
    };
    let threshold = (*threshold).max(ROOM_LIST_PAGINATION_THRESHOLD);
    if items_len > 0 && position as usize >= items_len.saturating_sub(threshold) {
        room_list_preload_pages(controller);
    }
}

#[cfg(not(target_arch = "wasm32"))]
static RT: Lazy<Runtime> = Lazy::new(|| {
    tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("tokio runtime")
});

#[cfg(target_arch = "wasm32")]
static RT: Lazy<Runtime> = Lazy::new(|| {
    tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .expect("tokio runtime")
});

delegate! { unit;
    send_queue_set_enabled(enabled: bool);
    set_typing(room_id: String, typing: bool);
    send_message(room_id: String, body: String, formatted_body: Option<String>);
    send_message_typed(room_id: String, body: String, formatted_body: Option<String>, send_type: MessageSendType);
    reply(room_id: String, in_reply_to: String, body: String, formatted_body: Option<String>);
    reply_typed(room_id: String, in_reply_to: String, body: String, formatted_body: Option<String>, send_type: MessageSendType);
    edit(room_id: String, target_event_id: String, new_body: String, formatted_body: Option<String>, is_emote: bool);
    edit_caption(room_id: String, target_event_id: String, caption: Option<String>, formatted_caption: Option<String>);
    edit_poll(room_id: String, poll_event_id: String, def: PollDefinition);
    redact(room_id: String, event_id: String, reason: Option<String>);
    react(room_id: String, event_id: String, emoji: String, shortcode: Option<String>, thread_root_event_id: Option<String>);
    send_thread_text(room_id: String, root_event_id: String, body: String,
                     reply_to_event_id: Option<String>, formatted_body: Option<String>);
    send_thread_text_typed(room_id: String, root_event_id: String, body: String,
                     reply_to_event_id: Option<String>, formatted_body: Option<String>,
                     send_type: MessageSendType);
    mark_read(room_id: String, send_public_receipt: bool);
    mark_read_at(room_id: String, event_id: String, send_public_receipt: bool);
    mark_thread_read_at(room_id: String, thread_root_event_id: String, event_id: String, send_public_receipt: bool);
    mark_fully_read_at(room_id: String, event_id: String, send_public_receipt: bool);
    set_mark_unread(room_id: String, unread: bool);
    ban_user(room_id: String, user_id: String, reason: Option<String>);
    unban_user(room_id: String, user_id: String, reason: Option<String>);
    kick_user(room_id: String, user_id: String, reason: Option<String>);
    invite_user(room_id: String, user_id: String);
    accept_invite(room_id: String);
    enable_room_encryption(room_id: String);
    set_room_name(room_id: String, name: String);
    set_room_topic(room_id: String, topic: String, formatted_topic: Option<String>);
    set_room_display_name(room_id: String, name: String);
    remove_room_avatar(room_id: String);
    set_pinned_events(room_id: String, event_ids: Vec<String>);
    set_room_favourite(room_id: String, fav: bool);
    set_room_low_priority(room_id: String, low: bool);
    is_event_read_by(room_id: String, event_id: String, user_id: String);
    knock(id_or_alias: String, via: Vec<String>);
    space_invite_user(space_id: String, user_id: String);
    leave_room(room_id: String);
    decline_call(room_id: String, notification_event_id: String);
    set_room_notification_mode(room_id: String, mode: FfiRoomNotificationMode);
    set_push_rule_enabled(kind: FfiPushRuleKind, rule_id: String, enabled: bool);
    set_event_notifications_enabled(rule_id: String, event_type: String, enabled: bool);
    set_reaction_notifications_enabled(enabled: bool);
    set_default_room_notification_mode(is_encrypted: bool, is_one_to_one: bool, mode: FfiRoomNotificationMode);
    set_room_canonical_alias(room_id: String, alias: Option<String>, alt_aliases: Vec<String>);
    set_room_directory_visibility(room_id: String, visibility: RoomDirectoryVisibility);
    set_room_join_rule(room_id: String, rule: RoomJoinRule, allowed_room_ids: Vec<String>);
    set_room_history_visibility(room_id: String, visibility: RoomHistoryVisibility);
    apply_power_level_changes(room_id: String, changes: RoomPowerLevelChanges);
    update_power_level_for_user(room_id: String, user_id: String, power_level: i64);
    ignore_user(user_id: String);
    unignore_user(user_id: String);
    set_invite_blocked(blocked: bool);
    set_profile_field(name: String, value: String);
    delete_profile_field(name: String);
    report_content(room_id: String, event_id: String, score: Option<i32>, reason: Option<String>);
    report_room(room_id: String, reason: Option<String>);
    send_poll_response(room_id: String, poll_event_id: String, answers: Vec<String>);
    send_poll_end(room_id: String, poll_event_id: String);
    space_add_child(space_id: String, child_room_id: String, order: Option<String>, suggested: Option<bool>);
    space_remove_child(space_id: String, child_room_id: String);
    stop_live_location(room_id: String);
    send_live_location(room_id: String, geo_uri: String);
    send_static_location(room_id: String, geo_uri: String, body: Option<String>);
    set_presence(state: Presence, status_msg: Option<String>);
    set_display_name(name: Option<String>);
    set_user_status(emoji: String, text: String);
    clear_user_status();
    set_user_call(joined_ts_ms: Option<i64>);
    clear_user_call();
    remove_avatar();
    optimize_stores();
    set_avatar_from_mxc(mxc: String);
    set_room_avatar_from_mxc(room_id: String, mxc: String);
    accept_knock_request(room_id: String, user_id: String);
    decline_knock_request(room_id: String, user_id: String, reason: Option<String>);
}

delegate! { result bool; is_user_ignored(user_id: String); is_space(room_id: String);
    paginate_backwards(room_id: String, count: u16);
    paginate_forwards(room_id: String, count: u16);
    paginate_thread(room_id: String, root_event_id: String, count: u16);
    mark_room_seen_latest(room_id: String, send_public_receipt: bool);
}

delegate! { result Vec<MemberSummary>; list_members(room_id: String); }
delegate! { result Vec<MemberSummary>; list_banned_members(room_id: String); }
delegate! { result Vec<RoomProfile>; list_invited(); }
delegate! { result Vec<String>; ignored_users(); }
delegate! { result Vec<DirectoryUser>; search_users(search_term: String, limit: u64); }
delegate! { result DirectoryUser; get_user_profile(user_id: String); }
delegate! { result ProfileCard; profile_card(user_id: String); }
delegate! { result MutualRooms; mutual_rooms(user_id: String); }
delegate! { result PublicRoomsPage; public_rooms(server: Option<String>, search: Option<String>, limit: u32, since: Option<String>, room_type_filter: Option<String>); }
delegate! { result RoomPowerLevels; room_power_levels(room_id: String); }
delegate! { result RoomDirectoryVisibility; room_directory_visibility(room_id: String); }
delegate! { result RoomJoinRule; room_join_rule(room_id: String); }
delegate! { result Vec<String>; room_join_rule_allow_list(room_id: String); }
delegate! { result RoomHistoryVisibility; room_history_visibility(room_id: String); }
delegate! { option String; room_inviter(room_id: String); }
delegate! { result Vec<SeenByEntry>; seen_by_for_event(room_id: String, event_id: String, limit: u32); }
delegate! { result OwnProfile; own_profile(); }
delegate! { result ChangePasswordOutcome; change_password(current_password: String, new_password: String, logout_devices: bool); }
delegate! { result String; upgrade_room(room_id: String, new_version: String); ensure_dm(user_id: String); ensure_dm_if_allowed(room_id: String, user_id: String); }
delegate! { result RoomActionState; room_action_state(room_id: String); }
delegate! { result MemberActionState; member_action_state(room_id: String, user_id: String); }
delegate! { result MessageActionState; message_action_state(room_id: String, event_id: String, sender_user_id: String); }
delegate! { result Vec<KnockRequestSummary>; list_knock_requests(room_id: String); }
delegate! { result bool; can_user_ban(room_id: String, user_id: String); can_user_invite(room_id: String, user_id: String); can_user_redact_other(room_id: String, user_id: String); }

delegate! { option FfiRoomNotificationMode; room_notification_mode(room_id: String); }
delegate! { option FfiRoomNotificationMode; user_defined_room_notification_mode(room_id: String); }
delegate! { result bool; is_push_rule_enabled(kind: FfiPushRuleKind, rule_id: String); }
delegate! { result Vec<FfiPushRule>; push_rules(); }
delegate! { result FfiStoreSizes; store_sizes(); }
delegate! { result Vec<String>; get_notification_keywords(); }
delegate! { unit; add_notification_keyword(keyword: String); remove_notification_keyword(keyword: String); }
delegate! { option String; event_at_timestamp(room_id: String, ts_ms: i64, backward: bool); }
delegate! { result bool; is_reaction_notifications_enabled(); }
delegate! { result bool; can_set_profile_fields(); }
delegate! { result Vec<ProfileField>; own_profile_fields(); }
delegate! { option bool; invite_blocked(); }
delegate! { option String; account_data(event_type: String); }
delegate! { unit; set_account_data(event_type: String, content_json: String); }
delegate! { result FfiRoomNotificationMode; get_default_room_notification_mode(is_encrypted: bool, is_one_to_one: bool); }
delegate! { option UnreadStats; room_unread_stats(room_id: String); }
delegate! { option RoomCallState; room_call_state(room_id: String); }
delegate! { option RoomInfoSnapshot; room_info_snapshot(room_id: String); }
delegate! { option RoomListMembership; room_membership(room_id: String); }
delegate! { option RoomTags; room_tags(room_id: String); }
delegate! { option String; dm_peer_user_id(room_id: String); resolve_room_id(id_or_alias: String); account_management_url(); }
delegate! { option SuccessorRoomInfo; room_successor(room_id: String); }
delegate! { option PredecessorRoomInfo; room_predecessor(room_id: String); }
delegate! { option bool; is_marked_unread(room_id: String); }

delegate! { plain Vec<MessageEvent>; recent_events(room_id: String, limit: u32); events_by_ids(room_id: String, event_ids: Vec<String>); }
delegate! { plain (); apply_sync_presence(state: Presence); }
delegate! { option MediaPreviewMode; media_preview_config(); }
delegate! { option LinkPreview; get_link_preview(url: String); }
delegate! { unit; set_media_preview_config(previews: MediaPreviewMode); }
delegate! { result Option<MessageEvent>; event_details(room_id: String, event_id: String); }
delegate! { result ForwardResult; forward_event(source_room_id: String, event_id: String, target_room_ids: Vec<String>); }
delegate! { plain_option Vec<String>; get_pinned_events(room_id: String); }
delegate! { plain Vec<String>; room_aliases(room_id: String); }
delegate! { plain i64; get_user_power_level(room_id: String, user_id: String); }
delegate! { plain Option<String>; fully_read_event_id(room_id: String); }
delegate! { plain OwnReceipt; own_last_read(room_id: String); }
delegate! { plain OwnReceipt; own_thread_last_read(room_id: String, thread_id: String); }
delegate! { plain HashMap<String, Vec<ReactionSummary>>; reactions_batch(room_id: String, event_ids: Vec<String>); }
delegate! { result HashMap<String, Vec<RoomHeroInfo>>; fetch_room_heroes(room_ids: Vec<String>); }
delegate! { plain Vec<ReactionSummary>; reactions_for_event(room_id: String, event_id: String); }
delegate! { plain Vec<SpaceInfo>; my_spaces(); }
delegate! { plain Vec<RoomSummary>; rooms(); }

delegate! { unit;
    set_image_pack_enabled(room_id: String, state_key: String, enabled: bool);
    remove_image_pack(room_id: String, state_key: String);
    record_emoji_use(emoji: String);
    send_sticker_mxc(room_id: String, mxc_url: String, body: String, info_json: Option<String>, thread_root_event_id: Option<String>);
    join_by_id_or_alias(id_or_alias: String, via: Vec<String>);
}

delegate! { result String;
    send_poll_start(room_id: String, def: PollDefinition);
    create_room(name: Option<String>, topic: Option<String>, invitees: Vec<String>, is_public: bool, room_alias: Option<String>);
    create_space(name: String, topic: Option<String>, is_public: bool, invitees: Vec<String>);
    save_image_pack(room_id: String, write_json: String);
    upload_bytes(bytes: Vec<u8>, mime: String);
    start_live_location(room_id: String, duration_ms: u64, description: Option<String>);
}

delegate! { result RoomPreview; room_preview(id_or_alias: String, via: Vec<String>); }
delegate! { result SpaceHierarchyPage; space_hierarchy(space_id: String, from: Option<String>, limit: u32, max_depth: Option<u32>, suggested_only: bool); }
delegate! { result Vec<SpaceParentInfo>; room_parent_spaces(room_id: String); }
delegate! { result Vec<SpaceSection>; list_sections(); }
delegate! { result SpaceSection; create_section(name: String, space_id: String); }
delegate! { unit;
    rename_section(tag: String, name: String);
    delete_section(tag: String);
    move_section(tag: String, index: u32);
    set_room_section(room_id: String, tag: Option<String>);
}

delegate! { result String;
    send_message_delayed(room_id: String, body: String, formatted_body: Option<String>, delay_ms: u64);
    send_delayed_attachment(room_id: String, att: AttachmentInfo, body: Option<String>, formatted_body: Option<String>, delay_ms: u64);
    send_delayed_poll(room_id: String, question: String, answers: Vec<String>, max_selections: u64, delay_ms: u64);
    upload_attachment_for_delayed(path: String, mime: String, filename: String);
    send_delayed_raw_json(room_id: String, event_type: String, content_json: String, delay_ms: u64);
}
delegate! { result bool; supports_delayed_events(); has_encrypted_rooms(); fetch_retention_configuration(); }
delegate! { result bool; session_hard_expired(); }
delegate! { result Vec<DelayedEventInfo>; list_delayed_events(); }
delegate! { plain u64; total_unread_notifications(); }
delegate! { plain (); wait_for_sync(); fetch_missing_global_profiles(); }
delegate! { unit; update_delayed_event(delay_id: String, action: String); }

#[cfg(not(target_family = "wasm"))]
delegate! { unit; clear_search_index(); run_search_backfill(); }
delegate! { result Vec<ImagePackSummary>; list_image_packs(room_id: String); list_all_image_packs(refresh: bool); }
delegate! { result bool; can_edit_image_packs(room_id: String); publish_room_alias(room_id: String, alias: String); unpublish_room_alias(room_id: String, alias: String); }
delegate! { result Vec<String>; suggest_image_shortcodes(bases: Vec<String>, taken: Vec<String>); }
delegate! { result Vec<RecentEmojiEntry>; recent_emoji(); }
delegate! { result ThreadSummary; thread_summary(room_id: String, root_event_id: String, per_page: u32, max_pages: u32); }
delegate! { plain Vec<ThreadUnreadCount>; thread_unread_counts(room_id: String); }
delegate! { result PresenceInfo; get_presence(user_id: String); }
delegate! { option RoomProfile; room_profile(room_id: String); }
delegate! { plain Vec<SpaceUnread>; space_unread_counts(); }
delegate! { plain_option RoomUpgradeLinks; room_upgrade_links(room_id: String); }
delegate! { plain bool; backup_exists_on_server(fetch: bool); set_key_backup_enabled(enabled: bool); retry_by_txn(room_id: String, txn_id: String);
    cancel_by_txn(room_id: String, txn_id: String);
    is_user_verified(user_id: String);
    all_users_verified(room_id: String);
    cancel_verification(flow_id: String, other_user_id: Option<String>);
    confirm_sas(flow_id: String, other_user_id: Option<String>);
    accept_verification_request(flow_id: String, other_user_id: Option<String>);
    accept_sas(flow_id: String, other_user_id: Option<String>);
}

#[derive(Object)]
pub struct Client {
    core: TokioDrop<Arc<CoreClient>>,
    store_dir: PathBuf,
    auto_download: auto_download::AutoDownload,
    guards: Mutex<Vec<tokio::task::JoinHandle<()>>>,
    send_observers: Arc<Mutex<HashMap<u64, Arc<dyn SendObserver>>>>,
    send_obs_counter: AtomicU64,
    send_tx: tokio::sync::mpsc::UnboundedSender<SendUpdate>,
    subs_counter: AtomicU64,
    timeline_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    timeline_sub_rooms: Mutex<HashMap<u64, OwnedRoomId>>,
    thread_timeline_subs: Mutex<HashMap<u64, (OwnedRoomId, OwnedEventId)>>,
    timeline_rooms: Arc<Mutex<HashMap<OwnedRoomId, usize>>>,
    typing_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    connection_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    inbox_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    receipts_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    room_list_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    room_list_cmds: Mutex<HashMap<u64, tokio::sync::mpsc::UnboundedSender<RoomListCmd>>>,
    send_queue_supervised: AtomicBool,
    call_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    live_location_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    beacon_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    recovery_state_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    backup_state_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    total_unread_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    account_data_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    room_state_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    retention_subs: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    pub app_in_foreground: Arc<AtomicUsize>,
    widget_handles: Mutex<HashMap<u64, Arc<WidgetDriverHandle>>>,
    widget_driver_tasks: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    widget_recv_tasks: Mutex<HashMap<u64, tokio::task::JoinHandle<()>>>,
    #[cfg(not(target_family = "wasm"))]
    qr: qr_login::QrState,
}

fn mages_client_metadata(redirect_uri: &Url) -> Raw<ClientMetadata> {
    let host_is_loopback = matches!(
        redirect_uri.host_str(),
        Some("localhost") | Some("127.0.0.1") | Some("[::1]")
    );
    let is_loopback_http = matches!(redirect_uri.scheme(), "http")
        && host_is_loopback
        && redirect_uri.port().is_some();

    let registered_redirect_uri = if is_loopback_http {
        let mut uri = redirect_uri.clone();
        uri.set_port(None)
            .expect("loopback http URL should accept clearing the port");
        uri
    } else {
        redirect_uri.clone()
    };

    let is_localhost = matches!(
        registered_redirect_uri.host_str(),
        Some("localhost") | Some("127.0.0.1") | Some("[::1]")
    );

    let is_web_redirect = matches!(registered_redirect_uri.scheme(), "http" | "https");
    let use_web_metadata = is_web_redirect && !is_localhost;

    let application_type = if use_web_metadata {
        ApplicationType::Web
    } else {
        ApplicationType::Native
    };

    let fallback_client_uri = Url::parse("https://github.com/mlm-games/mages").expect("valid URL");

    let client_uri = Localized::new(
        if use_web_metadata {
            Url::parse(&registered_redirect_uri.origin().ascii_serialization())
                .unwrap_or_else(|_| fallback_client_uri.clone())
        } else {
            fallback_client_uri.clone()
        },
        [],
    );

    let metadata = ClientMetadata {
        client_name: Some(Localized::new("Mages".to_owned(), [])),
        policy_uri: Some(client_uri.clone()),
        tos_uri: Some(client_uri.clone()),
        ..ClientMetadata::new(
            application_type,
            vec![OAuthGrantType::AuthorizationCode {
                redirect_uris: vec![registered_redirect_uri],
            }],
            client_uri,
        )
    };
    Raw::new(&metadata).expect("Couldn't serialize client metadata")
}

pub(crate) fn uploaded_image_info(
    data: &[u8],
    mime_type: &Mime,
) -> Option<matrix_sdk::attachment::AttachmentInfo> {
    use matrix_sdk::attachment::{AttachmentInfo, BaseImageInfo};

    if mime_type.type_() != mime::IMAGE {
        return None;
    }
    let image = decode_upright_image(data)?;
    let thumb = image.thumbnail(32, 32).to_rgba8();
    let blurhash = blurhash::encode_image(4, 3, &thumb).ok()?;
    Some(AttachmentInfo::Image(BaseImageInfo {
        width: matrix_sdk::ruma::UInt::new(u64::from(image.width())),
        height: matrix_sdk::ruma::UInt::new(u64::from(image.height())),
        size: matrix_sdk::ruma::UInt::new(data.len() as u64),
        blurhash: Some(blurhash),
        is_animated: (mime_type.essence_str() == "image/gif").then_some(true),
    }))
}

pub(crate) fn with_uploaded_image_info(
    config: matrix_sdk::attachment::AttachmentConfig,
    data: &[u8],
    mime_type: &Mime,
) -> matrix_sdk::attachment::AttachmentConfig {
    match uploaded_image_info(data, mime_type) {
        Some(info) => config.info(info),
        None => config,
    }
}

pub(crate) fn video_attachment_info(
    data: &[u8],
    ext: Option<&str>,
) -> Option<(
    matrix_sdk::attachment::AttachmentInfo,
    Option<matrix_sdk::attachment::Thumbnail>,
)> {
    use matrix_sdk::attachment::{AttachmentInfo, BaseVideoInfo, Thumbnail};

    let meta = video_meta::video_meta_from_bytes(data, ext)?;
    let poster = meta.poster;
    let info = AttachmentInfo::Video(BaseVideoInfo {
        duration: meta.duration_ms.map(Duration::from_millis),
        width: UInt::new(u64::from(meta.width)),
        height: UInt::new(u64::from(meta.height)),
        size: UInt::new(data.len() as u64),
        blurhash: poster.as_ref().and_then(|p| p.blurhash.clone()),
    });
    let thumbnail = poster.and_then(|poster| {
        let width = poster.width;
        let height = poster.height;
        let size = UInt::new(poster.jpeg.len() as u64)?;
        Some(Thumbnail {
            data: poster.jpeg,
            content_type: mime::IMAGE_JPEG,
            height: UInt::new(u64::from(height)).unwrap_or_default(),
            width: UInt::new(u64::from(width)).unwrap_or_default(),
            size,
        })
    });
    Some((info, thumbnail))
}

fn attachment_extension(filename: &str) -> Option<&str> {
    std::path::Path::new(filename)
        .extension()
        .and_then(|e| e.to_str())
}

fn decode_upright_image(data: &[u8]) -> Option<image::DynamicImage> {
    use image::ImageDecoder;

    let mut reader = image::ImageReader::new(std::io::Cursor::new(data))
        .with_guessed_format()
        .ok()?;
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(16_384);
    limits.max_image_height = Some(16_384);
    reader.limits(limits);
    let mut decoder = reader.into_decoder().ok()?;
    let orientation = decoder.orientation().ok()?;
    let mut image = image::DynamicImage::from_decoder(decoder).ok()?;
    image.apply_orientation(orientation);
    Some(image)
}

async fn queue_send_attachment_on_timeline(
    tl: &matrix_sdk_ui::timeline::Timeline,
    filename: String,
    mime_type: Mime,
    data: Vec<u8>,
    mut config: matrix_sdk_ui::timeline::AttachmentConfig,
    progress: Option<Box<dyn ProgressObserver>>,
) -> bool {
    let transaction_id = config
        .txn_id
        .clone()
        .unwrap_or_else(matrix_sdk::ruma::TransactionId::new);
    config.txn_id = Some(transaction_id.clone());
    let transaction_id = transaction_id.to_string();
    let total = data.len() as u64;
    let room = tl.room();

    room.client().send_queue().enable_upload_progress(true);
    let (_local_echoes, updates) = match room.send_queue().subscribe().await {
        Ok(value) => value,
        Err(error) => {
            warn!("cannot subscribe to send queue: {error}");
            return false;
        }
    };

    if let Some(observer) = progress.as_ref() {
        observer.on_progress(0, Some(total));
    }

    let source = matrix_sdk_ui::timeline::AttachmentSource::Data {
        bytes: data,
        filename,
    };
    if tl
        .send_attachment(source, mime_type, config)
        .use_send_queue()
        .await
        .is_err()
    {
        return false;
    }

    await_attachment_sent(updates, transaction_id, total, progress).await
}

async fn await_attachment_sent(
    mut updates: tokio::sync::broadcast::Receiver<matrix_sdk::send_queue::RoomSendQueueUpdate>,
    transaction_id: String,
    total: u64,
    progress: Option<Box<dyn ProgressObserver>>,
) -> bool {
    loop {
        match updates.recv().await {
            Ok(matrix_sdk::send_queue::RoomSendQueueUpdate::MediaUpload {
                related_to,
                progress: upload_progress,
                ..
            }) if related_to.as_str() == transaction_id.as_str() => {
                if let Some(observer) = progress.as_ref() {
                    observer.on_progress(
                        upload_progress.current as u64,
                        Some(upload_progress.total as u64),
                    );
                }
            }
            Ok(matrix_sdk::send_queue::RoomSendQueueUpdate::SentEvent {
                transaction_id: sent_transaction_id,
                ..
            }) if sent_transaction_id.as_str() == transaction_id.as_str() => {
                if let Some(observer) = progress {
                    observer.on_progress(total, Some(total));
                }
                return true;
            }
            Ok(matrix_sdk::send_queue::RoomSendQueueUpdate::SendError {
                transaction_id: failed_transaction_id,
                error,
                ..
            }) if failed_transaction_id.as_str() == transaction_id.as_str() => {
                warn!("send queue failed for {transaction_id}: {error}");
                return false;
            }
            Ok(matrix_sdk::send_queue::RoomSendQueueUpdate::CancelledLocalEvent {
                transaction_id: cancelled_transaction_id,
            }) if cancelled_transaction_id.as_str() == transaction_id.as_str() => {
                return false;
            }
            Ok(_) => {}
            Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => continue,
            Err(tokio::sync::broadcast::error::RecvError::Closed) => return false,
        }
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_millis() as u64
}

pub(crate) fn strip_matrix_path(mut u: Url) -> Url {
    if let Some(idx) = u.path().find("/_matrix/") {
        let new_path = u.path()[..idx].to_string();
        u.set_path(&new_path);
        u.set_query(None);
        u.set_fragment(None);
    }
    u
}

/// True for hard authentication failures (revoked/unknown token), false for
/// transport problems.
pub(crate) fn is_hard_auth_error(e: &matrix_sdk::Error) -> bool {
    use matrix_sdk::ruma::api::error::ErrorKind;
    matches!(e, matrix_sdk::Error::AuthenticationRequired)
        || matches!(e, matrix_sdk::Error::Http(inner) if is_hard_http_auth_error(inner))
        || matches!(e.client_api_error_kind(), Some(ErrorKind::UnknownToken(info)) if !info.soft_logout)
}

pub(crate) fn is_hard_http_auth_error(e: &matrix_sdk::HttpError) -> bool {
    use matrix_sdk::{HttpError, RefreshTokenError};
    use matrix_sdk::ruma::api::error::ErrorKind;
    match e {
        HttpError::RefreshToken(RefreshTokenError::RefreshTokenRequired) => true,
        HttpError::RefreshToken(RefreshTokenError::MatrixAuth(inner)) => {
            matches!(inner.client_api_error_kind(), Some(ErrorKind::UnknownToken(info)) if !info.soft_logout)
        }
        HttpError::RefreshToken(RefreshTokenError::OAuth(err)) => matches!(
            &**err,
            matrix_sdk::authentication::oauth::error::OAuthError::RefreshToken(
                matrix_sdk::authentication::oauth::error::RequestTokenError::ServerResponse(response)
            ) if *response.error()
                == matrix_sdk::authentication::oauth::error::BasicErrorResponseType::InvalidGrant
        ),
        _ => matches!(e.client_api_error_kind(), Some(ErrorKind::UnknownToken(info)) if !info.soft_logout),
    }
}

fn cache_dir(dir: &PathBuf) -> PathBuf {
    dir.join("media_cache")
}

/// Animated avatars have to be fetched whole, so this caps what is kept.
pub(crate) const MAX_AVATAR_MEDIA_BYTES: usize = 4 * 1024 * 1024;

#[cfg(not(target_family = "wasm"))]
pub(crate) fn sniff_image_extension(data: &[u8]) -> &'static str {
    if data.starts_with(&[0x1F, 0x8B]) {
        "tgs"
    } else if data.starts_with(&[0x89, b'P', b'N', b'G']) {
        "png"
    } else if data.starts_with(b"GIF87a") || data.starts_with(b"GIF89a") {
        "gif"
    } else if data.len() >= 12 && data.starts_with(b"RIFF") && &data[8..12] == b"WEBP" {
        "webp"
    } else if data.starts_with(&[0xFF, 0xD8, 0xFF]) {
        "jpg"
    } else {
        "img"
    }
}

fn media_policy_from(
    max_cache_size_bytes: Option<u64>,
    max_file_size_bytes: Option<u64>,
    last_access_expiry_days: Option<u64>,
) -> MediaRetentionPolicy {
    let mut policy = MediaRetentionPolicy::empty()
        .with_max_cache_size(max_cache_size_bytes)
        .with_max_file_size(max_file_size_bytes)
        .with_last_access_expiry(
            last_access_expiry_days.map(|days| Duration::from_secs(days.min(3650) * 86_400)),
        );
    if policy.has_limitations() {
        policy = policy.with_cleanup_frequency(Some(Duration::from_secs(86_400)));
    }
    policy
}

pub(crate) async fn read_media_policy(
    sdk: &SdkClient,
) -> Result<MediaRetentionPolicyInfo, matrix_sdk::Error> {
    let policy = sdk.media().media_retention_policy().await?;
    Ok(MediaRetentionPolicyInfo {
        max_cache_size_bytes: policy.max_cache_size,
        max_file_size_bytes: policy.max_file_size,
        last_access_expiry_days: policy
            .last_access_expiry
            .map(|expiry| expiry.as_secs() / 86_400),
    })
}

pub(crate) async fn apply_media_policy(
    sdk: &SdkClient,
    max_cache_size_bytes: Option<u64>,
    max_file_size_bytes: Option<u64>,
    last_access_expiry_days: Option<u64>,
) -> Result<(), matrix_sdk::Error> {
    let media = sdk.media();
    media
        .set_media_retention_policy(media_policy_from(
            max_cache_size_bytes,
            max_file_size_bytes,
            last_access_expiry_days,
        ))
        .await?;
    media.clean().await?;
    Ok(())
}

async fn apply_policy_and_restore(
    sdk: &SdkClient,
    policy: MediaRetentionPolicy,
) -> Result<(), matrix_sdk::Error> {
    let media = sdk.media();
    let previous = media.media_retention_policy().await?;
    media.set_media_retention_policy(policy).await?;
    let cleaned = media.clean().await;
    let restored = media.set_media_retention_policy(previous).await;
    cleaned?;
    restored?;
    Ok(())
}

pub(crate) async fn wipe_media_cache(sdk: &SdkClient) -> Result<(), matrix_sdk::Error> {
    apply_policy_and_restore(
        sdk,
        MediaRetentionPolicy::empty().with_max_cache_size(Some(0)),
    )
    .await
}

pub(crate) async fn expire_media_cache(
    sdk: &SdkClient,
    days: u64,
) -> Result<(), matrix_sdk::Error> {
    apply_policy_and_restore(
        sdk,
        MediaRetentionPolicy::empty().with_last_access_expiry(Some(Duration::from_secs(
            days.min(3650) * 86_400,
        ))),
    )
    .await
}

pub(crate) fn sanitize_filename(name: &str) -> String {
    let mut s = String::with_capacity(name.len());
    for ch in name.chars() {
        if ch.is_ascii_alphanumeric() || "-_.".contains(ch) {
            s.push(ch);
        } else {
            s.push('_');
        }
    }
    s.trim_matches('_').to_string()
}

/// Cache path for a media download. The name is content-addressed: two
/// downloads that start in the same millisecond must not write to one file,
/// which a clock-derived name cannot guarantee.
pub(crate) fn download_cache_file(
    dir: &std::path::Path,
    identity: &str,
    hint: Option<&str>,
    fallback: &str,
) -> PathBuf {
    let hint = hint
        .map(sanitize_filename)
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| fallback.to_string());
    let key = blake3::hash(identity.as_bytes()).to_hex().to_string();
    dir.join(format!("dl_{key}_{hint}"))
}

/// Writes through a sibling temp file so a crash mid-write cannot leave a
/// truncated file under the name the cache reuses.
pub(crate) fn write_cache_file(
    dir: &std::path::Path,
    out: &std::path::Path,
    data: &[u8],
) -> Result<(), FfiError> {
    static SEQ: AtomicU64 = AtomicU64::new(0);
    let seq = SEQ.fetch_add(1, Ordering::Relaxed);
    let tmp = dir.join(format!("write-{}-{seq}.part", now_ms()));
    std::fs::write(&tmp, data).ffi()?;
    if let Err(error) = std::fs::rename(&tmp, out) {
        std::fs::remove_file(&tmp).ok();
        return Err(FfiError::Msg(format!("cache write failed: {error}")));
    }
    Ok(())
}

pub(crate) fn safe_call<F: FnOnce()>(f: F) {
    let _ = catch_unwind(AssertUnwindSafe(f));
}

/// Refuses calls made from a tokio runtime worker thread (e.g. from inside
/// observer/listener callbacks, which run on the shared runtime).
#[track_caller]
pub(crate) fn check_not_on_runtime(caller: &'static str) -> Result<(), FfiError> {
    if tokio::runtime::Handle::try_current().is_ok() {
        return Err(FfiError::Msg(format!(
            "{caller}: must not be called from inside a client callback"
        )));
    }
    Ok(())
}

/// Account id prefix the login screen probes homeservers under.
pub(crate) const PROBE_ACCOUNT_PREFIX: &str = "probe_";

pub(crate) const HOMESERVER_DISCOVERY_TIMEOUT: Duration = Duration::from_secs(20);

/// [`matrix_sdk::timeout::timeout`], re-exported for the wasm bridge.
pub(crate) use matrix_sdk::timeout::timeout;

pub(crate) fn request_config(is_probe: bool) -> RequestConfig {
    let config = RequestConfig::new().timeout(if is_probe {
        Duration::from_secs(10)
    } else {
        Duration::from_secs(30)
    });

    if is_probe {
        config.disable_retry()
    } else {
        config
    }
}

pub(crate) fn sliding_sync_version_builder(use_direct_homeserver_url: bool) -> VersionBuilder {
    if use_direct_homeserver_url {
        VersionBuilder::Unstable
    } else {
        VersionBuilder::Discover
    }
}

async fn build_client(
    builder: matrix_sdk::ClientBuilder,
    is_probe: bool,
) -> Result<SdkClient, FfiError> {
    let build = builder.build();

    if !is_probe {
        return build
            .await
            .map_err(|e| FfiError::Msg(format!("failed to build client: {e}")));
    }

    match timeout(build, HOMESERVER_DISCOVERY_TIMEOUT).await {
        Ok(result) => result.map_err(|e| FfiError::Msg(format!("failed to build client: {e}"))),
        Err(_) => Err(FfiError::Msg(format!(
            "homeserver lookup timed out after {}s",
            HOMESERVER_DISCOVERY_TIMEOUT.as_secs()
        ))),
    }
}

#[export]
impl Client {
    #[uniffi::constructor]
    pub fn new(
        homeserver_url: String,
        base_store_dir: String,
        account_id: Option<String>,
        proxy: Option<String>,
        enable_share_history_on_invite: Option<bool>,
        restore_session: bool,
    ) -> Result<Self, FfiError> {
        platform::init_tracing();
        #[cfg(target_os = "android")]
        {
            android_tls::init();
            android_tls::check_tls()?;
        }

        let raw = homeserver_url.trim();
        let parsed_url = Url::parse(raw).ok();
        let server_name_or_url = if let Some(url) = parsed_url.clone() {
            strip_matrix_path(url).to_string()
        } else {
            raw.to_owned()
        };

        let store_dir_path = if let Some(ref id) = account_id {
            std::path::PathBuf::from(&base_store_dir)
                .join("accounts")
                .join(id)
        } else {
            std::path::PathBuf::from(&base_store_dir)
        };

        let is_probe = account_id
            .as_deref()
            .is_some_and(|id| id.starts_with(PROBE_ACCOUNT_PREFIX));

        let use_direct_homeserver_url =
            !is_probe && (restore_session || platform::has_session_file(&store_dir_path));

        #[cfg(not(target_family = "wasm"))]
        if !is_probe {
            let _ = std::fs::create_dir_all(&store_dir_path);
        }

        if !is_probe {
            platform::sweep_probe_dirs(&store_dir_path);
        }

        // NOTE: for previous unsafe wipes
        #[cfg(not(target_family = "wasm"))]
        if !is_probe && let Some(parent) = store_dir_path.parent() {
            let prefix = store_dir_path
                .file_name()
                .map(|n| format!("{}.trash.", n.to_string_lossy()))
                .unwrap_or_default();
            if let Ok(entries) = std::fs::read_dir(parent) {
                for entry in entries.flatten() {
                    let path = entry.path();
                    if let Some(name) = path.file_name().and_then(|n| n.to_str()) {
                        if name.starts_with(&prefix) {
                            let _ = std::fs::remove_dir_all(&path);
                        }
                    }
                }
            }
        }

        #[cfg(not(target_arch = "wasm32"))]
        let search_idx = if is_probe {
            None
        } else {
            Some(
                platform::search_index_config(&store_dir_path).ok_or_else(|| {
                    FfiError::Msg("failed to configure search index store".into())
                })?,
            )
        };

        let inner = RT.block_on(async {
            #[cfg(target_arch = "wasm32")]
            let client = {
                let mut builder = if use_direct_homeserver_url {
                    SdkClient::builder().homeserver_url(server_name_or_url.clone())
                } else {
                    SdkClient::builder().server_name_or_homeserver_url(server_name_or_url.clone())
                }
                .request_config(request_config(is_probe))
                .sliding_sync_version_builder(sliding_sync_version_builder(
                    use_direct_homeserver_url,
                ))
                .with_encryption_settings(EncryptionSettings {
                    auto_enable_cross_signing: true,
                    auto_enable_backups: true,
                    backup_download_strategy: BackupDownloadStrategy::OneShot,
                    ..Default::default()
                })
                .dm_room_definition(matrix_sdk_base::DmRoomDefinition::TwoMembers)
                .handle_refresh_tokens()
                .with_threading_support(ThreadingSupport::Enabled {
                    with_subscriptions: false,
                });
                if !is_probe {
                    builder = builder.indexeddb_store("mages_store", None);
                }
                if enable_share_history_on_invite.unwrap_or(true) {
                    builder = builder.with_enable_share_history_on_invite(true);
                } else {
                    builder = builder.with_enable_share_history_on_invite(false);
                }
                build_client(builder, is_probe).await
            };

            #[cfg(not(target_arch = "wasm32"))]
            let client = {
                let mut builder = if use_direct_homeserver_url {
                    SdkClient::builder().homeserver_url(server_name_or_url.clone())
                } else {
                    SdkClient::builder().server_name_or_homeserver_url(server_name_or_url.clone())
                }
                .request_config(request_config(is_probe))
                .sliding_sync_version_builder(sliding_sync_version_builder(
                    use_direct_homeserver_url,
                ))
                .with_encryption_settings(EncryptionSettings {
                    auto_enable_cross_signing: true,
                    auto_enable_backups: true,
                    backup_download_strategy: BackupDownloadStrategy::OneShot,
                    ..Default::default()
                })
                .dm_room_definition(matrix_sdk_base::DmRoomDefinition::TwoMembers)
                .handle_refresh_tokens()
                .with_threading_support(ThreadingSupport::Enabled {
                    with_subscriptions: false,
                });

                if let Some(idx) = search_idx {
                    builder = builder
                        .sqlite_store(&store_dir_path, None)
                        .search_index_store(SearchIndexStoreKind::EncryptedDirectory(
                            idx.dir, idx.key,
                        ));
                }

                if let Some(ref proxy_url) = proxy {
                    builder = builder.proxy(proxy_url);
                }

                if enable_share_history_on_invite.unwrap_or(true) {
                    builder = builder.with_enable_share_history_on_invite(true);
                } else {
                    builder = builder.with_enable_share_history_on_invite(false);
                }

                build_client(builder, is_probe).await
            };

            client
        })?;

        let core = Arc::new(RT.block_on(CoreClient::new(inner.clone())));
        let (send_tx, mut send_rx) = tokio::sync::mpsc::unbounded_channel::<SendUpdate>();

        let this = Self {
            core: TokioDrop::new(core.clone()),
            store_dir: store_dir_path,
            auto_download: auto_download::spawn(inner.clone()),
            guards: Mutex::new(vec![]),
            send_observers: Arc::new(Mutex::new(HashMap::new())),
            send_obs_counter: AtomicU64::new(0),
            send_tx,
            subs_counter: AtomicU64::new(0),
            timeline_subs: Mutex::new(HashMap::new()),
            timeline_sub_rooms: Mutex::new(HashMap::new()),
            thread_timeline_subs: Mutex::new(HashMap::new()),
            timeline_rooms: Arc::new(Mutex::new(HashMap::new())),
            typing_subs: Mutex::new(HashMap::new()),
            connection_subs: Mutex::new(HashMap::new()),
            inbox_subs: Mutex::new(HashMap::new()),
            receipts_subs: Mutex::new(HashMap::new()),
            room_list_subs: Mutex::new(HashMap::new()),
            room_list_cmds: Mutex::new(HashMap::new()),
            send_queue_supervised: AtomicBool::new(false),
            call_subs: Mutex::new(HashMap::new()),
            live_location_subs: Mutex::new(HashMap::new()),
            beacon_subs: Mutex::new(HashMap::new()),
            recovery_state_subs: Mutex::new(HashMap::new()),
            backup_state_subs: Mutex::new(HashMap::new()),
            total_unread_subs: Mutex::new(HashMap::new()),
            account_data_subs: Mutex::new(HashMap::new()),
            room_state_subs: Mutex::new(HashMap::new()),
            retention_subs: Mutex::new(HashMap::new()),
            widget_handles: Mutex::new(HashMap::new()),
            widget_driver_tasks: Mutex::new(HashMap::new()),
            widget_recv_tasks: Mutex::new(HashMap::new()),
            app_in_foreground: Arc::new(AtomicUsize::new(0)),
            #[cfg(not(target_family = "wasm"))]
            qr: qr_login::QrState::default(),
        };

        // send observer fan-out task
        {
            let observers = this.send_observers.clone();
            let h = spawn_task!(async move {
                while let Some(upd) = send_rx.recv().await {
                    let list: Vec<Arc<dyn SendObserver>> = {
                        let guard = observers.lock().unwrap_or_else(|e| e.into_inner());
                        guard.values().cloned().collect()
                    };
                    for obs in list {
                        let upd_clone = upd.clone();
                        safe_call(move || obs.on_update(upd_clone));
                    }
                }
            });
            this.guards
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .push(h);
        }

        // Session persistence - listen for token refreshes via subscribe_to_session_changes
        if !is_probe {
            let session_path = this.store_dir.clone();
            let sdk = this.core.sdk.clone();
            let h = spawn_task!(async move {
                let mut rx = sdk.subscribe_to_session_changes();
                loop {
                    match rx.recv().await {
                        Ok(matrix_sdk::SessionChange::TokensRefreshed) => {
                            platform::build_and_persist_session(&sdk, &session_path).await;
                        }
                        Ok(matrix_sdk::SessionChange::UnknownToken(info)) => {
                            if !info.soft_logout {
                                warn!(
                                    "Hard token invalidation for {} - abandoning store to avoid race with open handles",
                                    sdk.user_id().map(|u| u.to_string()).unwrap_or_default()
                                );
                                platform::remove_session_file(&session_path);
                                platform::trash_store_dir(&session_path);
                            }
                        }
                        Err(tokio::sync::broadcast::error::RecvError::Lagged(skipped)) => {
                            warn!(
                                skipped,
                                "session-change updates lagged; a token refresh may have been missed"
                            );
                        }
                        Err(e) => {
                            warn!("session-change subscription ended: {e:?}");
                            break;
                        }
                    }
                }
            });
            this.guards
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .push(h);
        }

        // Restore session
        #[cfg(not(target_family = "wasm"))]
        if !is_probe {
            RT.block_on(async {
                if let Some(info) = platform::load_session(&this.store_dir).await {
                    info!("Loading session for {} (auth: {})", info.user_id, info.auth_api);
                    if let Ok(user_id) = info.user_id.parse::<OwnedUserId>() {
                        let meta = SessionMeta {
                            user_id,
                            device_id: info.device_id.into(),
                        };
                        let tokens = SessionTokens {
                            access_token: info.access_token,
                            refresh_token: info.refresh_token,
                        };
                        let result = if info.auth_api == "oauth" {
                            if let Some(json) = &info.oauth_session
                                && let Ok(session) = serde_json::from_value::<OAuthSession>(json.clone())
                            {
                                Some(this.core.sdk.restore_session(session).await)
                            } else if info.client_id.is_none() {
                                warn!(
                                    "Stored OAuth session for {} is missing client_id; removing invalid session file and requiring re-login",
                                    info.user_id
                                );
                                platform::remove_session_file(&this.store_dir);
                                None
                            } else if let Some(cid) = &info.client_id {
                                Some(
                                    this.core
                                        .sdk
                                        .restore_session(OAuthSession {
                                            client_id: ClientId::new(cid.clone()),
                                            user: UserSession { meta, tokens },
                                        })
                                        .await,
                                )
                            } else {
                                None
                            }
                        } else {
                            Some(
                                this.core
                                    .sdk
                                    .restore_session(MatrixSession { meta, tokens })
                                    .await,
                            )
                        };

                        match result {
                            Some(Ok(())) => {
                                info!("restore_session succeeded");

                                this.core.ensure_sync_service().await;

                                this.ensure_send_queue_supervision();

                                this.core
                                    .sdk
                                    .send_queue()
                                    .respawn_tasks_for_rooms_with_unsent_requests()
                                    .await;
                            }
                            Some(Err(e)) => {
                                warn!("restore_session failed: {e:?}");
                                let is_auth_error = crate::is_hard_auth_error(&e);
                                if let Some(mut session_info) = platform::load_session(&this.store_dir).await {
                                    if is_auth_error {
                                        session_info.is_token_valid = false;
                                        let _ = platform::persist_session(&this.store_dir, &session_info).await;
                                        // Don't reset_store_dir here - the just-built SdkClient has open
                                        // SQLite handles on this directory. Wiping under a live client
                                        // races with those connections and can cause data loss.
                                        // The host (Kotlin) will detect is_token_valid=false and do a
                                        // clean teardown (close + drop the client, then delete the dir).
                                    } else {
                                        // Network error - keep token valid for offline use
                                        session_info.is_token_valid = true;
                                        let _ = platform::persist_session(&this.store_dir, &session_info).await;
                                    }
                                }
                            }
                            None => {}
                        }
                    }
                } else {
                    info!("No usable session found, starting fresh");
                }
            });
        }

        // Room key decryption retry task
        if !is_probe {
            let sdk = this.core.sdk.clone();
            let mgr = this.core.timeline_mgr.clone();
            let h = spawn_task!(async move {
                if let Some(mut stream) = sdk.encryption().room_keys_received_stream().await {
                    while let Some(batch) = stream.next().await {
                        let Ok(infos) = batch else { continue };
                        let mut by_room: HashMap<OwnedRoomId, Vec<String>> = HashMap::new();
                        for info in infos {
                            by_room
                                .entry(info.room_id.clone())
                                .or_default()
                                .push(info.session_id.clone());
                        }
                        for (rid, sessions) in by_room {
                            if let Some(tl) = mgr.timeline_for(&rid).await {
                                tl.retry_decryption(sessions).await;
                            }
                        }
                    }
                }
            });
            this.guards
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .push(h);
        }

        Ok(this)
    }

    async fn finish_login_setup(&self) {
        self.core
            .sdk
            .encryption()
            .wait_for_e2ee_initialization_tasks()
            .await;

        self.core.ensure_sync_service().await;

        self.ensure_send_queue_supervision();

        self.core
            .sdk
            .send_queue()
            .respawn_tasks_for_rooms_with_unsent_requests()
            .await;

        Self::persist_current_session(self).await;
    }

    /// Web has no filesystem to read a picked file from, so the wasm bridge
    /// takes the bytes directly and this is native-only.
    #[cfg_attr(target_family = "wasm", allow(unused_variables))]
    pub fn upload_pack_image_from_path(
        &self,
        path: String,
        mime: String,
    ) -> Result<image_packs::UploadedPackImage, FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "upload_pack_image_from_path: not supported on web".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        {
            let bytes = std::fs::read(&path)
                .map_err(|e| FfiError::Msg(format!("cannot read {path}: {e}")))?;
            RT.block_on(self.core.upload_pack_image(bytes, mime))
        }
    }

    #[cfg_attr(target_family = "wasm", allow(unused_variables))]
    pub fn set_avatar_from_path(&self, path: String, mime: String) -> Result<String, FfiError> {
        crate::check_not_on_runtime(stringify!(set_avatar_from_path))?;
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "set_avatar_from_path: not supported on web".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        {
            let bytes = std::fs::read(&path)
                .map_err(|e| FfiError::Msg(format!("cannot read {path}: {e}")))?;
            RT.block_on(self.core.set_avatar(bytes, mime))
        }
    }

    #[cfg_attr(target_family = "wasm", allow(unused_variables))]
    pub fn set_profile_banner_from_path(&self, path: String, mime: String) -> Result<String, FfiError> {
        crate::check_not_on_runtime(stringify!(set_profile_banner_from_path))?;
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "set_profile_banner_from_path: not supported on web".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        {
            let bytes = std::fs::read(&path)
                .map_err(|e| FfiError::Msg(format!("cannot read {path}: {e}")))?;
            RT.block_on(self.core.set_profile_banner(bytes, mime))
        }
    }

    #[cfg_attr(target_family = "wasm", allow(unused_variables))]
    pub fn set_room_avatar_from_path(
        &self,
        room_id: String,
        path: String,
        mime: String,
    ) -> Result<String, FfiError> {
        crate::check_not_on_runtime(stringify!(set_room_avatar_from_path))?;
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "set_room_avatar_from_path: not supported on web".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        {
            let bytes = std::fs::read(&path)
                .map_err(|e| FfiError::Msg(format!("cannot read {path}: {e}")))?;
            RT.block_on(self.core.set_room_avatar(room_id, bytes, mime))
        }
    }

    pub fn pack_image_to_cache(
        &self,
        mxc_url: String,
        width: u32,
        height: u32,
    ) -> Result<String, FfiError> {
        let (media_id, data) = RT.block_on(self.core.pack_image_bytes(mxc_url, width, height))?;

        let dir = cache_dir(&self.store_dir);
        platform::ensure_dir(&dir);
        let path = dir.join(sanitize_filename(&format!(
            "pack-{width}x{height}-{media_id}"
        )));
        std::fs::write(&path, &data)
            .map_err(|e| FfiError::Msg(format!("cache write failed: {e}")))?;
        Ok(path.to_string_lossy().into_owned())
    }

    pub fn search_room(
        &self,
        room_id: String,
        query: String,
        limit: u32,
        offset: Option<u32>,
    ) -> Result<SearchPage, FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg("search_room: not supported on web".into()));
        #[cfg(not(target_family = "wasm"))]
        RT.block_on(self.core.search_room(room_id, query, limit, offset))
    }

    pub fn whoami(&self) -> Option<String> {
        self.core.whoami()
    }
    pub fn is_logged_in(&self) -> bool {
        self.core.is_logged_in()
    }

    fn next_sub_id(&self) -> u64 {
        self.subs_counter
            .fetch_add(1, Ordering::Relaxed)
            .wrapping_add(1)
    }

    pub fn observe_typing(&self, room_id: String, observer: Box<dyn TypingObserver>) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return 0;
        };
        let obs: Arc<dyn TypingObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, typing_subs, async move {
            core.drive_typing(&rid, obs).await;
        })
    }

    pub fn unobserve_typing(&self, sub_id: u64) -> bool {
        unsub!(self, typing_subs, sub_id)
    }

    pub fn observe_receipts(&self, room_id: String, observer: Box<dyn ReceiptsObserver>) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return 0;
        };
        let obs: Arc<dyn ReceiptsObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, receipts_subs, async move {
            core.drive_receipts(&rid, obs).await;
        })
    }

    pub fn unobserve_receipts(&self, sub_id: u64) -> bool {
        unsub!(self, receipts_subs, sub_id)
    }

    pub fn observe_own_receipt(&self, room_id: String, observer: Box<dyn ReceiptsObserver>) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return 0;
        };
        let obs: Arc<dyn ReceiptsObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, receipts_subs, async move {
            core.drive_own_receipt(&rid, obs).await;
        })
    }

    pub fn observe_timeline(&self, room_id: String, observer: Box<dyn TimelineObserver>) -> u64 {
        let Ok(room_id) = OwnedRoomId::try_from(room_id) else {
            return 0;
        };
        let obs: Arc<dyn TimelineObserver> = Arc::from(observer);
        let me = self
            .core
            .sdk
            .user_id()
            .map(|u| u.to_string())
            .unwrap_or_default();
        let mgr = self.core.timeline_mgr.clone();
        let core = self.core.clone();
        let sub_room_id = room_id.clone();
        let is_first = {
            let mut rooms = self
                .timeline_rooms
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            let count = rooms.entry(room_id.clone()).or_insert(0usize);
            *count += 1;
            *count == 1
        };
        let id = self.next_sub_id();
        self.timeline_sub_rooms
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, sub_room_id);
        let handle = spawn_task!(async move {
            let Some(tl) = mgr.timeline_for(&room_id).await else {
                safe_call(|| obs.on_error("timeline unavailable".into()));
                return;
            };

            let c = core.clone();
            let _ = spawn_task!(async move {
                c.ensure_sync_active().await;
            });
            if is_first {
                core.subscribe_room_full_timeline_when_ready(&room_id).await;
            }

            crate::observe::drive_timeline(tl, &room_id, &me, obs, None).await;
        });
        self.timeline_subs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, handle);
        id
    }

    pub fn observe_thread_timeline(
        &self,
        room_id: String,
        root_event_id: String,
        observer: Box<dyn TimelineObserver>,
    ) -> u64 {
        let Ok(room_id) = OwnedRoomId::try_from(room_id) else {
            return 0;
        };
        let Ok(root_event_id) = OwnedEventId::try_from(root_event_id) else {
            return 0;
        };
        let obs: Arc<dyn TimelineObserver> = Arc::from(observer);
        let me = self
            .core
            .sdk
            .user_id()
            .map(|u| u.to_string())
            .unwrap_or_default();
        let mgr = self.core.timeline_mgr.clone();
        let core = self.core.clone();
        let key = (room_id.clone(), root_event_id.clone());
        let sub_room_id = room_id.clone();
        self.core
            .timeline_mgr
            .retain_thread_timeline(&room_id, &root_event_id);
        let is_first = {
            let mut rooms = self
                .timeline_rooms
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            let count = rooms.entry(room_id.clone()).or_insert(0usize);
            *count += 1;
            *count == 1
        };
        let id = self.next_sub_id();
        self.thread_timeline_subs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, key);
        self.timeline_sub_rooms
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, sub_room_id);
        let handle = spawn_task!(async move {
            let Some(tl) = mgr.thread_timeline_for(&room_id, &root_event_id).await else {
                safe_call(|| obs.on_error("timeline unavailable".into()));
                return;
            };

            let c = core.clone();
            let _ = spawn_task!(async move {
                c.ensure_sync_active().await;
            });
            if is_first {
                core.subscribe_room_full_timeline_when_ready(&room_id).await;
            }

            crate::observe::drive_timeline(tl, &room_id, &me, obs, Some(&root_event_id)).await;
        });
        self.timeline_subs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, handle);
        id
    }

    fn release_timeline_room(&self, sub_id: u64) {
        if let Some(rid) = self
            .timeline_sub_rooms
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&sub_id)
        {
            let mut rooms = self
                .timeline_rooms
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            if let Some(count) = rooms.get_mut(&rid) {
                *count = count.saturating_sub(1);
                if *count == 0 {
                    rooms.remove(&rid);
                }
            }
        }
    }

    pub fn unobserve_timeline(&self, sub_id: u64) -> bool {
        let is_thread = self
            .thread_timeline_subs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .contains_key(&sub_id);
        if is_thread {
            return self.unobserve_thread_timeline(sub_id);
        }
        self.release_timeline_room(sub_id);
        unsub!(self, timeline_subs, sub_id)
    }

    pub fn unobserve_thread_timeline(&self, sub_id: u64) -> bool {
        self.release_timeline_room(sub_id);
        let key = self
            .thread_timeline_subs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&sub_id);
        let aborted = unsub!(self, timeline_subs, sub_id);
        if let Some(key) = key {
            self.core
                .timeline_mgr
                .release_thread_timeline(&key.0, &key.1);
        }
        aborted
    }

    pub fn observe_room_list(&self, observer: Box<dyn RoomListObserver>) -> u64 {
        let obs: Arc<dyn RoomListObserver> = Arc::from(observer);
        let core = self.core.clone();
        let store_dir = self.store_dir.clone();
        let id = self.next_sub_id();
        let (cmd_tx, mut cmd_rx) = tokio::sync::mpsc::unbounded_channel::<RoomListCmd>();
        self.room_list_cmds
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, cmd_tx);

        let h = spawn_task!(async move {
            core.ensure_sync_service().await;
            let svc = loop {
                if let Some(s) = core
                    .sync_service
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .as_ref()
                    .cloned()
                {
                    break s;
                }
                sleep(Duration::from_millis(200)).await;
            };
            let rls = svc.room_list_service();
            let Ok(all) = rls.all_rooms().await else {
                return;
            };
            let (stream, controller) = all.entries_with_dynamic_adapters(ROOM_LIST_PAGE_SIZE);
            tokio::pin!(stream);
            room_list_set_filter(&controller, false);
            use matrix_sdk_ui::room_list_service::RoomListItem;
            let mut items = Vector::<RoomListItem>::new();
            let mut last_visible_range: Option<(Vec<u64>, usize)> = None;
            loop {
                tokio::select! {
                    Some(cmd) = cmd_rx.recv() => {
                        match cmd {
                            RoomListCmd::SetUnreadOnly(unread_only) => {
                                last_visible_range = None;
                                room_list_set_filter(&controller, unread_only);
                            }
                            RoomListCmd::UpdateVisibleRange((range, threshold)) => {
                                last_visible_range = Some((range, threshold));
                                room_list_maybe_paginate(
                                    &controller,
                                    items.len(),
                                    last_visible_range.as_ref(),
                                );
                            }
                        }
                    }
                    Some(diffs) = stream.next() => {
                        if CoreClient::apply_vector_diff(&mut items, diffs) {
                            room_list_maybe_paginate(
                                &controller,
                                items.len(),
                                last_visible_range.as_ref(),
                            );
                            let snapshot = core.build_room_list_snapshot(&items).await;
                            let _ = platform::write_room_list_cache(&store_dir, &snapshot).await;
                            let obs_clone = obs.clone();
                            safe_call(move || obs_clone.on_reset(snapshot));
                        }
                    }
                    else => break,
                }
            }
        });
        self.room_list_subs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, h);
        id
    }

    pub fn unobserve_room_list(&self, token: u64) -> bool {
        self.room_list_cmds
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&token);
        unsub!(self, room_list_subs, token)
    }

    pub fn room_list_set_unread_only(&self, token: u64, unread_only: bool) -> bool {
        if let Some(tx) = self
            .room_list_cmds
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&token)
            .cloned()
        {
            tx.send(RoomListCmd::SetUnreadOnly(unread_only)).is_ok()
        } else {
            false
        }
    }

    pub fn room_list_update_visible_range(
        &self,
        token: u64,
        range: Vec<u64>,
        threshold: u32,
    ) -> Result<(), FfiError> {
        let tx = {
            let guard = self
                .room_list_cmds
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            guard.get(&token).cloned()
        };
        let Some(tx) = tx else {
            return Err(FfiError::Msg(
                "room list subscription is no longer active".into(),
            ));
        };
        tx.send(RoomListCmd::UpdateVisibleRange((range, threshold as usize)))
            .map_err(|_| FfiError::Msg("room list subscription is no longer active".into()))
    }

    /// Prefetch full-timeline subscriptions for viewport rooms (and re-assert
    /// on room open). Rejects malformed input synchronously, the subscribe
    /// itself is spawned so Kotlin's dispatcher is never blocked waiting for
    /// sync.
    pub fn subscribe_rooms(&self, room_ids: Vec<String>) -> Result<(), FfiError> {
        use matrix_sdk::ruma::OwnedRoomId;
        let mut rids = Vec::with_capacity(room_ids.len());
        for (index, id) in room_ids.iter().enumerate() {
            let rid = OwnedRoomId::try_from(id.as_str())
                .map_err(|error| FfiError::Msg(format!("room_ids[{index}]: {error}")))?;
            rids.push(rid);
        }
        if rids.is_empty() {
            return Ok(());
        }
        let core = self.core.clone();
        let _ = spawn_task!(async move {
            core.ensure_sync_active().await;
            core.subscribe_rooms_full_timeline(&rids).await;
        });
        Ok(())
    }

    pub fn start_call_inbox(&self, observer: Box<dyn CallObserver>) -> u64 {
        let obs: Arc<dyn CallObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, call_subs, async move {
            core.drive_call_inbox(obs).await;
        })
    }

    pub fn stop_call_inbox(&self, token: u64) -> bool {
        unsub!(self, call_subs, token)
    }

    pub fn observe_room_call_state(
        &self,
        room_id: String,
        observer: Box<dyn RoomCallStateObserver>,
    ) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            warn!("observe_room_call_state: invalid room id");
            return 0;
        };
        let obs: Arc<dyn RoomCallStateObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, call_subs, async move {
            core.drive_room_call_state(&rid, obs).await;
        })
    }

    pub fn unobserve_room_call_state(&self, sub_id: u64) -> bool {
        unsub!(self, call_subs, sub_id)
    }

    pub fn observe_room_info(&self, room_id: String, observer: Box<dyn RoomInfoObserver>) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            warn!("observe_room_info: invalid room id");
            return 0;
        };
        let obs: Arc<dyn RoomInfoObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, call_subs, async move {
            core.drive_room_info(&rid, obs).await;
        })
    }

    pub fn unobserve_room_info(&self, sub_id: u64) -> bool {
        unsub!(self, call_subs, sub_id)
    }

    pub fn observe_room_membership(
        &self,
        room_id: String,
        observer: Box<dyn RoomMembershipObserver>,
    ) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            warn!("observe_room_membership: invalid room id");
            return 0;
        };
        let obs: Arc<dyn RoomMembershipObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, call_subs, async move {
            core.drive_room_membership(&rid, obs).await;
        })
    }

    pub fn unobserve_room_membership(&self, sub_id: u64) -> bool {
        unsub!(self, call_subs, sub_id)
    }

    pub fn observe_call_decline(
        &self,
        room_id: String,
        notification_event_id: String,
        observer: Box<dyn CallDeclineObserver>,
    ) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            warn!("observe_call_decline: invalid room id");
            return 0;
        };
        let Ok(eid) = OwnedEventId::try_from(notification_event_id) else {
            warn!(room_id = %rid, "observe_call_decline: invalid notification event id");
            return 0;
        };
        let obs: Arc<dyn CallDeclineObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, call_subs, async move {
            core.drive_call_decline(&rid, &eid, obs).await;
        })
    }

    pub fn unobserve_call_decline(&self, sub_id: u64) -> bool {
        unsub!(self, call_subs, sub_id)
    }

    pub fn observe_live_location(
        &self,
        room_id: String,
        observer: Box<dyn LiveLocationObserver>,
    ) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return 0;
        };
        let obs: Arc<dyn LiveLocationObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, live_location_subs, async move {
            core.drive_live_location(&rid, obs).await;
        })
    }

    pub fn unobserve_live_location(&self, sub_id: u64) -> bool {
        unsub!(self, live_location_subs, sub_id)
    }

    pub fn subscribe_to_own_beacon_info_updates(
        &self,
        listener: Box<dyn BeaconInfoListener>,
    ) -> u64 {
        use futures_util::pin_mut;
        let Ok(stream) = self.core.sdk.observe_own_beacon_info_updates() else {
            return 0;
        };
        let obs: Arc<dyn BeaconInfoListener> = Arc::from(listener);
        sub_manager!(self, beacon_subs, async move {
            pin_mut!(stream);
            while let Some(update) = stream.next().await {
                let ffi_update = BeaconInfoUpdate {
                    room_id: update.room_id.to_string(),
                    event_id: update.event_id.to_string(),
                    live: update.content.live,
                };
                safe_call(|| obs.on_update(ffi_update));
            }
        })
    }

    pub fn unsubscribe_from_own_beacon_info_updates(&self, sub_id: u64) -> bool {
        unsub!(self, beacon_subs, sub_id)
    }

    pub fn monitor_connection(&self, observer: Box<dyn ConnectionObserver>) -> u64 {
        let sdk = self.core.sdk.clone();
        let obs: Arc<dyn ConnectionObserver> = Arc::from(observer);
        sub_manager!(self, connection_subs, async move {
            let mut last_state = ConnectionState::Disconnected;
            let mut session_rx = sdk.subscribe_to_session_changes();
            loop {
                tokio::select! {
                    Ok(change) = session_rx.recv() => {
                        let current = match change {
                            matrix_sdk::SessionChange::TokensRefreshed => ConnectionState::Connected,
                            matrix_sdk::SessionChange::UnknownToken(_) => ConnectionState::Reconnecting { attempt: 1, next_retry_secs: 5 },
                        };
                        if !matches!((&current, &last_state), (ConnectionState::Connected, ConnectionState::Connected) | (ConnectionState::Disconnected, ConnectionState::Disconnected)) {
                            obs.on_connection_change(current.clone());
                            last_state = current;
                        }
                    }
                    _ = sleep(Duration::from_secs(30)) => {
                        let current = if sdk.is_active() { ConnectionState::Connected } else { ConnectionState::Disconnected };
                        if !matches!((&current, &last_state), (ConnectionState::Connected, ConnectionState::Connected) | (ConnectionState::Disconnected, ConnectionState::Disconnected)) {
                            obs.on_connection_change(current.clone());
                            last_state = current;
                        }
                    }
                }
            }
        })
    }

    pub fn unobserve_connection(&self, sub_id: u64) -> bool {
        unsub!(self, connection_subs, sub_id)
    }

    pub fn observe_sends(&self, observer: Box<dyn SendObserver>) -> u64 {
        let id = self
            .send_obs_counter
            .fetch_add(1, Ordering::Relaxed)
            .wrapping_add(1);
        self.send_observers
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(id, Arc::from(observer));
        id
    }

    pub fn unobserve_sends(&self, id: u64) -> bool {
        self.send_observers
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&id)
            .is_some()
    }

    pub fn observe_recovery_state(&self, observer: Box<dyn RecoveryStateObserver>) -> u64 {
        let obs: Arc<dyn RecoveryStateObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, recovery_state_subs, async move {
            core.drive_recovery_state(obs).await;
        })
    }

    pub fn unobserve_recovery_state(&self, sub_id: u64) -> bool {
        unsub!(self, recovery_state_subs, sub_id)
    }

    pub fn observe_backup_state(&self, observer: Box<dyn BackupStateObserver>) -> u64 {
        let obs: Arc<dyn BackupStateObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, backup_state_subs, async move {
            core.drive_backup_state(obs).await;
        })
    }

    pub fn unobserve_backup_state(&self, sub_id: u64) -> bool {
        unsub!(self, backup_state_subs, sub_id)
    }

    pub fn observe_total_unread(&self, observer: Box<dyn U64Observer>) -> u64 {
        let obs: Arc<dyn U64Observer> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, total_unread_subs, async move {
            core.drive_total_unread(obs).await;
        })
    }

    pub fn unobserve_total_unread(&self, sub_id: u64) -> bool {
        unsub!(self, total_unread_subs, sub_id)
    }

    pub fn observe_account_data(&self, observer: Box<dyn AccountDataObserver>) -> u64 {
        let obs: Arc<dyn AccountDataObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, account_data_subs, async move {
            core.drive_account_data(obs).await;
        })
    }

    pub fn unobserve_account_data(&self, sub_id: u64) -> bool {
        unsub!(self, account_data_subs, sub_id)
    }

    pub fn observe_room_state_events(
        &self,
        room_id: String,
        event_type: String,
        observer: Box<dyn RoomStateObserver>,
    ) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return 0;
        };
        let obs: Arc<dyn RoomStateObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, room_state_subs, async move {
            core.drive_room_state_events(&rid, event_type, obs).await;
        })
    }

    pub fn unobserve_room_state_events(&self, sub_id: u64) -> bool {
        unsub!(self, room_state_subs, sub_id)
    }

    pub fn observe_room_retention(
        &self,
        room_id: String,
        observer: Box<dyn RetentionObserver>,
    ) -> u64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return 0;
        };
        let obs: Arc<dyn RetentionObserver> = Arc::from(observer);
        let core = self.core.clone();
        sub_manager!(self, retention_subs, async move {
            core.drive_room_retention(&rid, obs).await;
        })
    }

    pub fn unobserve_room_retention(&self, sub_id: u64) -> bool {
        unsub!(self, retention_subs, sub_id)
    }

    pub fn start_verification_inbox(&self, observer: Box<dyn VerificationInboxObserver>) -> u64 {
        let core = self.core.clone();
        let obs: Arc<dyn VerificationInboxObserver> = Arc::from(observer);
        sub_manager!(self, inbox_subs, async move {
            core.start_verification_inbox(&*obs).await;
        })
    }

    pub fn unobserve_verification_inbox(&self, sub_id: u64) -> bool {
        unsub!(self, inbox_subs, sub_id)
    }

    pub fn load_room_list_cache(&self) -> Vec<RoomListEntry> {
        RT.block_on(async { platform::load_room_list_cache(&self.store_dir).await })
    }

    pub fn is_foregrounded(&self) -> bool {
        self.app_in_foreground.load(Ordering::Acquire) > 0
    }

    pub fn enter_foreground(&self) {
        let prev = self.app_in_foreground.fetch_add(1, Ordering::AcqRel);
        if prev == 0 {
            let _ = RT.block_on(async {
                self.core.ensure_sync_service().await;
                if let Some(svc) = self
                    .core
                    .sync_service
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .as_ref()
                    .cloned()
                {
                    let _ = svc.start().await;
                }
                self.core.sdk.send_queue().set_enabled(true).await;
                let _ = self
                    .core
                    .sdk
                    .send_queue()
                    .respawn_tasks_for_rooms_with_unsent_requests()
                    .await;

                // Re-assert for every observed room
                let rooms: Vec<OwnedRoomId> = self
                    .timeline_rooms
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .keys()
                    .cloned()
                    .collect();
                for rid in rooms {
                    let core = self.core.clone();
                    spawn_detached!(async move {
                        core.subscribe_room_full_timeline(&rid).await;
                    });
                }
            });
        }
    }

    pub fn enter_background(&self) {
        let prev = self.app_in_foreground.fetch_sub(1, Ordering::AcqRel);
        if prev == 1 {
            let _ = RT.block_on(async {
                if let Some(svc) = self
                    .core
                    .sync_service
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .as_ref()
                    .cloned()
                {
                    let _ = svc.stop().await;
                }
            });
        }
        if prev == 0 {
            self.app_in_foreground.store(0, Ordering::Release);
        }
    }

    pub fn start_supervised_sync(&self, observer: Box<dyn SyncObserver>) {
        let obs: Arc<dyn SyncObserver> = Arc::from(observer);
        let svc_slot = self.core.sync_service.clone();
        let in_foreground = self.app_in_foreground.clone();
        let h = spawn_task!(async move {
            obs.on_state(SyncStatus {
                phase: SyncPhase::Idle,
                message: None,
            });
            let svc = loop {
                if let Some(s) = svc_slot
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .as_ref()
                    .cloned()
                {
                    break s;
                }
                sleep(Duration::from_millis(200)).await;
            };
            let mut st = svc.state();
            svc.start().await;
            while let Some(state) = st.next().await {
                match state {
                    State::Idle => obs.on_state(SyncStatus {
                        phase: SyncPhase::Idle,
                        message: None,
                    }),
                    State::Running => obs.on_state(SyncStatus {
                        phase: SyncPhase::Running,
                        message: None,
                    }),
                    State::Offline => obs.on_state(SyncStatus {
                        phase: SyncPhase::BackingOff,
                        message: Some("Offline (auto-retrying)".into()),
                    }),
                    State::Terminated => {
                        obs.on_state(SyncStatus {
                            phase: SyncPhase::Idle,
                            message: Some("Sync stopped".into()),
                        });
                        if in_foreground.load(Ordering::Acquire) > 0 {
                            sleep(Duration::from_millis(500)).await;
                            svc.start().await;
                        }
                    }
                    State::Error(err) => {
                        obs.on_state(SyncStatus {
                            phase: SyncPhase::Error,
                            message: Some(format!("Sync error: {err}")),
                        });
                        sleep(Duration::from_secs(2)).await;
                        if in_foreground.load(Ordering::Acquire) > 0 {
                            svc.start().await;
                        }
                    }
                }
            }
        });
        self.guards
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push(h);
    }

    pub(crate) fn ensure_send_queue_supervision(&self) {
        if self.send_queue_supervised.swap(true, Ordering::AcqRel) {
            return;
        }
        let sdk = self.core.sdk.clone();
        let tx = self.send_tx.clone();
        let h = spawn_task!(async move {
            let mut rx = sdk.send_queue().subscribe();
            let mut errors_rx = sdk.send_queue().subscribe_errors();
            let mut attempts: HashMap<String, u32> = HashMap::new();
            loop {
                tokio::select! {
                    upd = rx.recv() => {
                        let upd = match upd {
                            Ok(u) => u,
                            Err(tokio::sync::broadcast::error::RecvError::Lagged(skipped)) => {
                                warn!(skipped, "send-queue updates lagged; retry state may be stale");
                                continue;
                            }
                            Err(e) => {
                                warn!("send-queue subscription ended: {e:?}");
                                break;
                            }
                        };
                        let room_id_str = upd.room_id.to_string();
                        if let Some(u) =
                            crate::core::map_send_queue_update(&room_id_str, upd.update, &mut attempts)
                        {
                            let _ = tx.send(u);
                        }
                    }
                    err = errors_rx.recv() => {
                        match err {
                            Ok(err) => {
                                if let Some(update) = crate::core::map_send_queue_error(err) {
                                    let _ = tx.send(update);
                                }
                            }
                            Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => continue,
                            Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
                        }
                    }
                }
            }
        });
        self.guards
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push(h);
    }

    fn reset_send_queue_supervision(&self) {
        self.send_queue_supervised.store(false, Ordering::Release);
    }

    pub fn resume_active_ui(&self) {
        RT.block_on(async {
            self.core.ensure_sync_active().await;
        });
        self.reset_send_queue_supervision();
        self.ensure_send_queue_supervision();
    }

    pub fn login_password(&self, username: String, password: String) -> Result<String, FfiError> {
        RT.block_on(async {
            self.core
                .sdk
                .matrix_auth()
                .login_username(&username, &password)
                .send()
                .await
                .map_err(|e| FfiError::Msg(format!("login failed: {e}")))?;
            self.finish_login_setup().await;
            Ok(self.core.user_id_str())
        })
    }

    pub fn homeserver_login_details(&self) -> HomeserverLoginDetails {
        RT.block_on(async {
            let (supports_sso, supports_password) =
                match self.core.sdk.matrix_auth().get_login_types().await {
                    Ok(resp) => {
                        use matrix_sdk::ruma::api::client::session::get_login_types::v3::LoginType;
                        (
                            resp.flows.iter().any(|f| matches!(f, LoginType::Sso(_))),
                            resp.flows
                                .iter()
                                .any(|f| matches!(f, LoginType::Password(_))),
                        )
                    }
                    Err(e) => {
                        warn!("get_login_types failed: {e:?}");
                        (false, false)
                    }
                };

            let supports_oauth = match self.core.sdk.oauth().server_metadata().await {
                Ok(_) => true,
                Err(e) => {
                    if !e.is_not_supported() {
                        warn!("OAuth discovery failed, treating as unsupported: {e:?}");
                    }
                    false
                }
            };

            let supports_qr_login =
                match self.core.sdk.oauth().msc_4388_rendezvous_server_supported().await {
                    Ok(supported) => supported,
                    Err(e) => {
                        warn!("rendezvous discovery failed, treating as unsupported: {e:?}");
                        false
                    }
                };

            let homeserver_url = self.core.sdk.homeserver().to_string();

            HomeserverLoginDetails {
                homeserver_url,
                supports_oauth,
                supports_sso,
                supports_password,
                supports_qr_login,
            }
        })
    }

    pub fn login_oauth(&self, redirect_uri: String) -> Result<String, FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "login_oauth: use async version on web".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async {
            let redirect = Url::parse(&redirect_uri).ffi()?;
            let metadata = mages_client_metadata(&redirect);
            let auth_data = self
                .core
                .sdk
                .oauth()
                .login(redirect, None, Some(metadata.into()), None)
                .build()
                .await
                .map_err(|e| FfiError::Msg(format!("oauth: {e}")))?;
            Ok(auth_data.url.to_string())
        })
    }

    pub fn complete_oauth_login(&self, callback_url: String) -> Result<String, FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "complete_oauth_login: use async version on web".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async {
            let url = Url::parse(&callback_url).ffi()?;
            self.core
                .sdk
                .oauth()
                .finish_login(UrlOrQuery::Url(url))
                .await
                .map_err(|e| FfiError::Msg(format!("oauth finish failed: {e}")))?;
            self.finish_login_setup().await;
            Ok(self.core.user_id_str())
        })
    }

    pub fn login_sso_loopback(
        &self,
        opener: Box<dyn UrlOpener>,
        device_name: Option<String>,
    ) -> Result<(), FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "login_sso_loopback: not supported on wasm".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async {
            self.core
                .sdk
                .matrix_auth()
                .login_sso(move |sso_url: String| async move {
                    let _ = opener.open(sso_url);
                    Ok(())
                })
                .server_builder(
                    LocalServerBuilder::new().ip_address(LocalServerIpAddress::Localhostv4),
                )
                .initial_device_display_name(device_name.as_deref().unwrap_or("Mages"))
                .send()
                .await
                .ffi()?;
            self.finish_login_setup().await;
            Ok(())
        })
    }

    pub fn login_oauth_loopback(
        &self,
        opener: Box<dyn UrlOpener>,
        device_name: Option<String>,
    ) -> Result<(), FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "login_oauth_loopback: not supported on wasm".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async {
            let oauth = self.core.sdk.oauth();
            let (redirect_uri, server_handle) = LocalServerBuilder::new()
                .ip_address(LocalServerIpAddress::Localhostv4)
                .spawn()
                .await
                .ffi()?;
            let registration_data = mages_client_metadata(&redirect_uri).into();
            let auth_data = oauth
                .login(redirect_uri, None, Some(registration_data), None)
                .build()
                .await
                .ffi()?;
            let _ = opener.open(auth_data.url.to_string());
            let callback_query = server_handle.await.or_ffi("No OAuth callback received")?;
            oauth
                .finish_login(UrlOrQuery::Query(callback_query.0))
                .await
                .ffi()?;
            if let Some(name) = device_name {
                let _ = self.core.rename_own_device(&name).await;
            }
            self.finish_login_setup().await;
            Ok(())
        })
    }

    pub fn start_oauth_login(&self, redirect_uri: String) -> Result<String, FfiError> {
        RT.block_on(async {
            let oauth = self.core.sdk.oauth();
            let redirect_uri = Url::parse(&redirect_uri).ffi()?;
            let registration_data = mages_client_metadata(&redirect_uri).into();
            let auth_data = oauth
                .login(redirect_uri, None, Some(registration_data), None)
                .build()
                .await
                .ffi()?;
            Ok(auth_data.url.to_string())
        })
    }

    pub fn finish_oauth_login(
        &self,
        callback_data: String,
        device_name: Option<String>,
    ) -> Result<(), FfiError> {
        RT.block_on(async {
            let oauth = self.core.sdk.oauth();
            let callback = Url::parse(&callback_data)
                .map(UrlOrQuery::Url)
                .unwrap_or_else(|_| UrlOrQuery::Query(callback_data));
            oauth.finish_login(callback).await.ffi()?;
            if let Some(name) = device_name {
                let _ = self.core.rename_own_device(&name).await;
            }
            self.finish_login_setup().await;
            Ok(())
        })
    }

    pub fn start_sso_login(
        &self,
        redirect_uri: String,
        idp_id: Option<String>,
    ) -> Result<String, FfiError> {
        RT.block_on(async {
            let auth = self.core.sdk.matrix_auth();
            let url = auth
                .get_sso_login_url(&redirect_uri, idp_id.as_deref())
                .await
                .ffi()?;
            Ok(url)
        })
    }

    pub fn finish_sso_login(
        &self,
        callback_url: String,
        device_name: Option<String>,
    ) -> Result<(), FfiError> {
        RT.block_on(async {
            let auth = self.core.sdk.matrix_auth();
            let callback_url = Url::parse(&callback_url).ffi()?;
            let mut builder = auth
                .login_with_sso_callback(UrlOrQuery::Url(callback_url))
                .ffi()?;
            if let Some(name) = device_name.as_deref() {
                builder = builder.initial_device_display_name(name);
            }
            let _response = builder.await.ffi()?;
            self.finish_login_setup().await;
            Ok(())
        })
    }

    pub fn logout(&self) -> bool {
        self.shutdown();
        let _ = RT.block_on(async { self.core.sdk.logout().await });
        platform::remove_session_file(&self.store_dir);
        platform::reset_store_dir(&self.store_dir);
        true
    }

    pub fn login(
        &self,
        username: String,
        password: String,
        device_display_name: Option<String>,
    ) -> Result<(), FfiError> {
        RT.block_on(async {
            self.core
                .login_password(
                    PasswordLoginKind::Username,
                    username,
                    password,
                    None,
                    device_display_name,
                )
                .await?;
            self.finish_authenticated_setup(true).await;
            Ok(())
        })
    }

    pub fn login_email(
        &self,
        email: String,
        password: String,
        device_display_name: Option<String>,
    ) -> Result<(), FfiError> {
        RT.block_on(async {
            self.core
                .login_password(
                    PasswordLoginKind::Email,
                    email,
                    password,
                    None,
                    device_display_name,
                )
                .await?;
            self.finish_authenticated_setup(true).await;
            Ok(())
        })
    }

    pub fn login_phone(
        &self,
        country: String,
        phone: String,
        password: String,
        device_display_name: Option<String>,
    ) -> Result<(), FfiError> {
        RT.block_on(async {
            self.core
                .login_password(
                    PasswordLoginKind::Phone,
                    phone,
                    password,
                    Some(country),
                    device_display_name,
                )
                .await?;
            self.finish_authenticated_setup(true).await;
            Ok(())
        })
    }

    async fn finish_authenticated_setup(&self, persist_session: bool) {
        self.core.finish_authenticated_setup_common().await;
        self.ensure_send_queue_supervision();

        if persist_session {
            Self::persist_current_session(self).await;
        }
    }

    pub fn send_existing_attachment(
        &self,
        room_id: String,
        att: AttachmentInfo,
        body: Option<String>,
        formatted_body: Option<String>,
        progress: Option<Box<dyn ProgressObserver>>,
    ) -> Result<(), FfiError> {
        if let Some(p) = progress.as_ref() {
            p.on_progress(0, None);
        }
        let result =
            RT.block_on(
                self.core
                    .send_existing_attachment(room_id, att, body, formatted_body),
            );
        if let Some(p) = progress {
            p.on_progress(1, Some(1));
        }
        result
    }

    pub fn download_media(
        &self,
        mxc_uri: String,
        dest_path: String,
        encrypted_json: Option<String>,
    ) -> Result<DownloadResult, FfiError> {
        RT.block_on(async {
            let source = if let Some(json) = encrypted_json {
                let enc_file: matrix_sdk::ruma::events::room::EncryptedFile =
                    serde_json::from_str(&json).ffi()?;
                MediaSource::Encrypted(Box::new(enc_file))
            } else {
                MediaSource::Plain(matrix_sdk::ruma::OwnedMxcUri::from(mxc_uri))
            };
            let request = MediaRequestParameters {
                source,
                format: MediaFormat::File,
            };
            let data = self
                .core
                .sdk
                .media()
                .get_media_content(&request, true)
                .await
                .ffi()?;
            #[cfg(not(target_family = "wasm"))]
            {
                std::fs::write(&dest_path, &data).ffi()?;
            }
            Ok(DownloadResult {
                path: dest_path,
                bytes: data.len() as u64,
            })
        })
    }

    pub fn download_thumbnail(
        &self,
        mxc_uri: String,
        dest_path: String,
        width: u32,
        height: u32,
    ) -> Result<DownloadResult, FfiError> {
        RT.block_on(async {
            let uri = matrix_sdk::ruma::OwnedMxcUri::from(mxc_uri);
            let settings = matrix_sdk::media::MediaThumbnailSettings::with_method(
                matrix_sdk::ruma::api::client::media::get_content_thumbnail::v3::Method::Scale,
                UInt::try_from(width).unwrap_or(UInt::MIN),
                UInt::try_from(height).unwrap_or(UInt::MIN),
            );
            let settings = matrix_sdk::media::MediaThumbnailSettings {
                animated: true,
                ..settings
            };
            let request = MediaRequestParameters {
                source: MediaSource::Plain(uri),
                format: MediaFormat::Thumbnail(settings),
            };
            let data = self
                .core
                .sdk
                .media()
                .get_media_content(&request, true)
                .await
                .ffi()?;
            #[cfg(not(target_family = "wasm"))]
            {
                std::fs::write(&dest_path, &data).ffi()?;
            }
            Ok(DownloadResult {
                path: dest_path,
                bytes: data.len() as u64,
            })
        })
    }

    pub fn fetch_notification(
        &self,
        room_id: String,
        event_id: String,
    ) -> Result<Option<RenderedNotification>, FfiError> {
        RT.block_on(async {
            let rid = OwnedRoomId::try_from(room_id).ffi()?;
            let eid = matrix_sdk::ruma::OwnedEventId::try_from(event_id).ffi()?;

            self.core.ensure_sync_service().await;
            let process_setup = {
                let g = self
                    .core
                    .sync_service
                    .lock()
                    .unwrap_or_else(|e| e.into_inner());
                if let Some(sync) = g.as_ref().cloned() {
                    NotificationProcessSetup::SingleProcess { sync_service: sync }
                } else {
                    NotificationProcessSetup::MultipleProcesses
                }
            };

            let nc = match NotificationClient::new(self.core.sdk.clone(), process_setup).await {
                Ok(v) => v,
                Err(e) => {
                    warn!("NotificationClient::new failed: {e:?}");
                    return Ok(None);
                }
            };
            let item = nc.get_notification(&rid, &eid).await.ffi()?;
            let call_is_audio = self
                .core
                .sdk
                .get_room(&rid)
                .and_then(|room| crate::core::room_call_is_audio(&room));
            match item {
                NotificationStatus::Event(notif) => Ok(map_notification_item_to_rendered(
                    &rid,
                    &eid,
                    &notif,
                    call_is_audio,
                )),
                _ => Ok(None),
            }
        })
    }

    pub fn enable_recovery(&self, observer: Box<dyn RecoveryObserver>) -> bool {
        let sdk = self.core.sdk.clone();
        let store = self.store_dir.clone();
        let obs: Arc<dyn RecoveryObserver> = Arc::from(observer);
        let h = spawn_task!(async move {
            obs.on_progress("Starting recovery setup...".into());
            match sdk.encryption().recovery().enable().await {
                Ok(key) => {
                    platform::build_and_persist_session(&sdk, &store).await;
                    obs.on_done(key);
                }
                Err(e) => obs.on_error(format!("Recovery setup failed: {e}")),
            }
        });
        self.guards
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push(h);
        true
    }

    pub fn recover_with_key(&self, recovery_key: String) -> Result<(), FfiError> {
        RT.block_on(async {
            self.core
                .sdk
                .encryption()
                .recovery()
                .recover(&recovery_key)
                .await
                .ffi()
        })
    }

    pub fn disable_recovery(&self) -> Result<(), FfiError> {
        RT.block_on(async {
            self.core
                .sdk
                .encryption()
                .recovery()
                .disable()
                .await
                .ffi()?;
            Self::persist_current_session(self).await;
            Ok(())
        })
    }

    pub fn recovery_state(&self) -> RecoveryState {
        RT.block_on(async {
            match self.core.sdk.encryption().recovery().state() {
                matrix_sdk::encryption::recovery::RecoveryState::Disabled => {
                    RecoveryState::Disabled
                }
                matrix_sdk::encryption::recovery::RecoveryState::Enabled => RecoveryState::Enabled,
                matrix_sdk::encryption::recovery::RecoveryState::Incomplete => {
                    RecoveryState::Incomplete
                }
                _ => RecoveryState::Unknown,
            }
        })
    }

    pub fn backup_state(&self) -> BackupState {
        RT.block_on(async {
            #[allow(unreachable_patterns)]
            match self.core.sdk.encryption().backups().state() {
                matrix_sdk::encryption::backups::BackupState::Unknown => BackupState::Unknown,
                matrix_sdk::encryption::backups::BackupState::Creating => BackupState::Creating,
                matrix_sdk::encryption::backups::BackupState::Enabling => BackupState::Enabling,
                matrix_sdk::encryption::backups::BackupState::Resuming => BackupState::Resuming,
                matrix_sdk::encryption::backups::BackupState::Enabled => BackupState::Enabled,
                matrix_sdk::encryption::backups::BackupState::Downloading => {
                    BackupState::Downloading
                }
                matrix_sdk::encryption::backups::BackupState::Disabling => BackupState::Disabling,
                _ => BackupState::Unknown,
            }
        })
    }

    pub fn reset_recovery_key(&self) -> Result<String, FfiError> {
        RT.block_on(async {
            self.core
                .sdk
                .encryption()
                .recovery()
                .reset_key()
                .await
                .ffi()
        })
    }

    pub fn devices(&self) -> Result<Vec<DeviceSummary>, FfiError> {
        RT.block_on(async {
            let user_id = self.core.sdk.user_id().or_ffi("no user")?.to_owned();
            self.core.devices_for(&user_id).await
        })
    }

    pub fn devices_for_user(&self, user_id: String) -> Result<Vec<DeviceSummary>, FfiError> {
        RT.block_on(async {
            let user_id = CoreClient::parse_uid(&user_id)?;
            self.core.devices_for(&user_id).await
        })
    }

    pub fn rename_own_device(&self, name: String) -> Result<(), FfiError> {
        RT.block_on(self.core.rename_own_device(&name))
    }

    pub fn device_id(&self) -> Option<String> {
        self.core.own_device_id().map(|d| d.to_string())
    }

    pub fn start_element_call(
        &self,
        room_id: String,
        element_call_url: Option<String>,
        parent_url: Option<String>,
        use_controlled_audio_devices: bool,
        intent: ElementCallIntent,
        observer: Box<dyn CallWidgetObserver>,
        language_tag: Option<String>,
        theme: Option<String>,
    ) -> Result<CallSessionInfo, FfiError> {
        let inner = self.core.sdk.clone();
        let obs: Arc<dyn CallWidgetObserver> = Arc::from(observer);
        let session_id = self.next_sub_id();
        let lang = language_tag
            .as_deref()
            .and_then(|s| LanguageTag::parse(s).ok());
        let (widget_settings, widget_url, widget_base_url, resolved_parent) = RT.block_on(async {
            let rid = OwnedRoomId::try_from(room_id.as_str()).ffi()?;
            let Some(room) = inner.get_room(&rid) else {
                return Err(ffi_err!("room not found"));
            };
            let element_call_url = element_call_url.ok_or_else(|| {
                ffi_err!("element_call_url is required - platform must provide embedded URL or explicit fallback")
            })?;
            let resolved_parent = parent_url.unwrap_or_else(|| element_call_url.clone());
            let props = VirtualElementCallWidgetProperties {
                element_call_url,
                parent_url: Some(resolved_parent.clone()),
                widget_id: format!("mages-ecall-{}", session_id),
                ..VirtualElementCallWidgetProperties::default()
            };
            let is_dm = room.is_dm();
            let widget_intent = match (intent, is_dm) {
                (ElementCallIntent::StartCall, true) => WidgetIntent::StartCallDm,
                (ElementCallIntent::JoinExisting, true) => WidgetIntent::JoinExistingDm,
                (ElementCallIntent::StartCall, false) => WidgetIntent::StartCall,
                (ElementCallIntent::JoinExisting, false) => WidgetIntent::JoinExisting,
                (ElementCallIntent::StartCallVoiceDm, _) => WidgetIntent::StartCallDmVoice,
                (ElementCallIntent::JoinExistingVoiceDm, _) => WidgetIntent::JoinExistingDmVoice,
            };
            let config = VirtualElementCallWidgetConfig {
                controlled_audio_devices: Some(use_controlled_audio_devices),
                preload: Some(false),
                app_prompt: Some(false),
                confine_to_room: Some(true),
                hide_screensharing: Some(false),
                intent: Some(widget_intent),
                ..VirtualElementCallWidgetConfig::default()
            };
            let settings = WidgetSettings::new_virtual_element_call_widget(props, config).ffi()?;
            let client_props = ClientProperties::new("org.mlm.mages", lang, theme);
            let url = settings
                .generate_webview_url(&room, client_props)
                .await
                .ffi()?;
            let widget_base_url = settings.base_url().map(|u| u.to_string());
            info!(
                "Starting Element Call - parent_url: {}, widget_url: {}, widget_base_url: {:?}",
                resolved_parent,
                url,
                widget_base_url
            );
            Ok::<_, FfiError>((
                settings,
                url.to_string(),
                widget_base_url,
                Some(resolved_parent),
            ))
        })?;
        let (driver, handle) = WidgetDriver::new(widget_settings);
        let cap_provider = ElementCallCapabilitiesProvider {};
        let handle = Arc::new(handle);
        self.widget_handles
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(session_id, handle.clone());
        let recv_task = {
            let obs = obs.clone();
            spawn_task!(async move {
                while let Some(msg) = handle.recv().await {
                    safe_call(|| obs.on_to_widget(msg));
                }
            })
        };
        self.widget_recv_tasks
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(session_id, recv_task);
        let inner2 = self.core.sdk.clone();
        let room_str = room_id.clone();
        let driver_task = spawn_task!(async move {
            if let Ok(rid) = OwnedRoomId::try_from(room_str.as_str()) {
                if let Some(room) = inner2.get_room(&rid) {
                    let _ = driver.run(room, cap_provider).await;
                }
            }
        });
        self.widget_driver_tasks
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .insert(session_id, driver_task);
        Ok(CallSessionInfo {
            session_id,
            widget_url,
            widget_base_url,
            parent_url: resolved_parent,
        })
    }

    pub fn call_widget_from_webview(&self, session_id: u64, message: String) -> bool {
        if let Some(handle) = self
            .widget_handles
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&session_id)
            .cloned()
        {
            handle.send(message)
        } else {
            false
        }
    }

    pub fn stop_element_call(&self, session_id: u64) -> bool {
        let mut any = false;
        if let Some(h) = self
            .widget_driver_tasks
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&session_id)
        {
            h.abort();
            any = true;
        }
        if let Some(h) = self
            .widget_recv_tasks
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&session_id)
        {
            h.abort();
            any = true;
        }
        self.widget_handles
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .remove(&session_id);
        any
    }

    pub fn register_unifiedpush(
        &self,
        app_id: String,
        pushkey: String,
        gateway_url: String,
        device_display_name: String,
        lang: String,
        profile_tag: Option<String>,
    ) -> bool {
        #[cfg(target_family = "wasm")]
        return false;
        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async {
            use matrix_sdk::ruma::push::PushFormat;
            let client_secret = self
                .core
                .sdk
                .user_id()
                .map(|u| {
                    use std::collections::hash_map::DefaultHasher;
                    use std::hash::{Hash, Hasher};
                    let mut hasher = DefaultHasher::new();
                    u.as_str().hash(&mut hasher);
                    format!("{:x}", hasher.finish())
                })
                .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
            let mut http_data = HttpPusherData::new(gateway_url.clone());
            http_data.format = Some(PushFormat::EventIdOnly);
            http_data.data.insert(
                "default_payload".to_owned(),
                serde_json::json!({ "cs": client_secret }).into(),
            );
            let init = PusherInit {
                ids: PusherIds::new(pushkey.clone(), app_id.clone()),
                kind: PusherKind::Http(http_data),
                app_display_name: "Mages".into(),
                device_display_name,
                profile_tag,
                lang,
            };
            let pusher: Pusher = init.into();
            self.core.sdk.pusher().set(pusher, true).await.is_ok()
        })
    }

    pub fn unregister_unifiedpush(&self, app_id: String, pushkey: String) -> bool {
        #[cfg(target_family = "wasm")]
        return false;
        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async {
            self.core
                .sdk
                .pusher()
                .delete(PusherIds::new(app_id.into(), pushkey.into()))
                .await
                .is_ok()
        })
    }

    pub fn homeserver_url(&self) -> String {
        self.core.sdk.homeserver().to_string()
    }

    pub fn server_name(&self) -> Option<String> {
        self.core
            .sdk
            .session_meta()
            .map(|m| m.user_id.server_name().to_string())
    }

    // Unused rn, but maybe later
    pub fn tile_server(&self) -> Option<String> {
        RT.block_on(self.core.sdk.tile_server())
            .map(|ts| ts.map_style_url)
    }

    pub fn cross_signing_status(&self) -> Result<HashMap<String, bool>, FfiError> {
        RT.block_on(async {
            let status = self
                .core
                .sdk
                .encryption()
                .cross_signing_status()
                .await
                .or_ffi("cross-signing unavailable")?;
            let mut map = HashMap::new();
            map.insert("has_master".into(), status.has_master);
            map.insert("has_self_signing".into(), status.has_self_signing);
            map.insert("has_user_signing".into(), status.has_user_signing);
            Ok(map)
        })
    }

    pub fn setup_recovery(&self, observer: Box<dyn RecoveryObserver>) -> bool {
        self.enable_recovery(observer)
    }

    pub fn send_attachment_from_path(
        &self,
        request: SendAttachmentRequest,
        progress: Option<Box<dyn ProgressObserver>>,
    ) -> bool {
        RT.block_on(async {
            let SendAttachmentRequest {
                room_id,
                path,
                mime,
                filename,
                caption,
                formatted_caption,
                reply_to_event_id,
                thread_root_event_id,
                voice_duration_ms,
                voice_waveform,
                is_voice,
                txn_id,
            } = request;
            let data = match std::fs::read(&path) {
                Ok(d) => d,
                Err(e) => {
                    warn!("cannot read file {path}: {e:?}");
                    return false;
                }
            };
            let mime_type: Mime = mime.parse().unwrap_or(mime::APPLICATION_OCTET_STREAM);
            let fname = filename.unwrap_or_else(|| {
                std::path::Path::new(&path)
                    .file_name()
                    .map(|n| n.to_string_lossy().to_string())
                    .unwrap_or("file".into())
            });
            let thread_root = thread_root_event_id.filter(|id| !id.trim().is_empty());
            let tl = match thread_root.as_deref() {
                Some(root) => self.core.thread_timeline(&room_id, root).await,
                None => self.core.timeline(&room_id).await,
            };
            let Some(tl) = tl else {
                return false;
            };

            let mut config = matrix_sdk_ui::timeline::AttachmentConfig::default();
            config.info = uploaded_image_info(&data, &mime_type);
            if mime_type.type_() == mime::VIDEO
                && let Some((info, thumbnail)) =
                    video_attachment_info(&data, attachment_extension(&fname))
            {
                config.info = Some(info);
                config.thumbnail = thumbnail;
            }
            if mime_type.type_() == mime::AUDIO
                && (is_voice == Some(true)
                    || voice_duration_ms.is_some()
                    || voice_waveform.as_ref().is_some_and(|w| !w.is_empty()))
            {
                let base = matrix_sdk::attachment::BaseAudioInfo {
                    duration: voice_duration_ms.map(Duration::from_millis),
                    size: UInt::new(data.len() as u64),
                    waveform: voice_waveform
                        .map(|w| w.into_iter().map(|v| v.clamp(0.0, 1.0)).collect()),
                };
                config.info = Some(if is_voice == Some(true) {
                    matrix_sdk::attachment::AttachmentInfo::Voice(base)
                } else {
                    matrix_sdk::attachment::AttachmentInfo::Audio(base)
                });
            }
            if let Some(c) = caption {
                config.caption = Some(if let Some(fc) = formatted_caption {
                    matrix_sdk::ruma::events::room::message::TextMessageEventContent::html(c, fc)
                } else {
                    matrix_sdk::ruma::events::room::message::TextMessageEventContent::plain(c)
                });
            }
            if let Some(reply_id) = reply_to_event_id
                .as_deref()
                .and_then(|reply_id| matrix_sdk::ruma::EventId::parse(reply_id).ok())
            {
                config.in_reply_to = Some(reply_id);
            }
            if let Some(t) = txn_id.filter(|t| !t.trim().is_empty()) {
                config.txn_id = Some(t.into());
            }
            queue_send_attachment_on_timeline(&tl, fname, mime_type, data, config, progress).await
        })
    }

    pub fn send_sticker_from_path(
        &self,
        room_id: String,
        path: String,
        mime: String,
        body: String,
        filename: Option<String>,
        progress: Option<Box<dyn ProgressObserver>>,
    ) -> bool {
        let _ = &filename;
        RT.block_on(async {
            let Ok(rid) = OwnedRoomId::try_from(room_id.as_str()) else {
                return false;
            };
            if self.core.sdk.get_room(&rid).is_none() {
                return false;
            }
            let Some(tl) = self.core.timeline(&room_id).await else {
                return false;
            };
            let data = match std::fs::read(&path) {
                Ok(d) => d,
                Err(e) => {
                    warn!("cannot read file {path}: {e:?}");
                    return false;
                }
            };
            let mime_type: Mime = mime.parse().unwrap_or(mime::IMAGE_PNG);
            if !mime.starts_with("image/") && !crate::image_packs::is_tgs_mime(&mime_type) {
                return false;
            }
            let data_len = data.len();

            if let Some(p) = progress.as_ref() {
                p.on_progress(0, Some(data_len as u64));
            }

            let upload = self.core.sdk.media().upload(&mime_type, data, None).await;

            let Ok(response) = upload else {
                return false;
            };

            if let Some(p) = progress.as_ref() {
                p.on_progress(data_len as u64 / 2, Some(data_len as u64));
            }

            use matrix_sdk::ruma::assign;
            use matrix_sdk::ruma::events::room::ImageInfo;
            use matrix_sdk::ruma::events::sticker::StickerEventContent;

            let info = assign!(ImageInfo::new(), {
                mimetype: Some(mime_type.to_string()),
                size: matrix_sdk::ruma::UInt::new(data_len as u64),
            });

            let content = StickerEventContent::new(body, info, response.content_uri);

            let result = tl.send(content.into()).await;

            if let Some(p) = progress {
                p.on_progress(data_len as u64, Some(data_len as u64));
            }

            result.is_ok()
        })
    }

    pub fn download_sticker_to_cache(
        &self,
        info: StickerInfo,
        filename_hint: Option<String>,
    ) -> Result<DownloadResult, FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg("file downloads not supported on web".into()));

        #[cfg(not(target_family = "wasm"))]
        {
            let dir = cache_dir(&self.store_dir);
            platform::ensure_dir(&dir);
            let identity = format!(
                "{}|{}",
                info.mxc_uri,
                info.encrypted
                    .as_ref()
                    .map(|enc| enc.json.as_str())
                    .unwrap_or_default()
            );
            let out = download_cache_file(&dir, &identity, filename_hint.as_deref(), "sticker.bin");
            if let Ok(meta) = std::fs::metadata(&out) {
                return Ok(DownloadResult {
                    path: out.to_string_lossy().to_string(),
                    bytes: meta.len(),
                });
            }

            RT.block_on(async {
                let source = if let Some(enc) = info.encrypted.as_ref() {
                    let ef: matrix_sdk::ruma::events::room::EncryptedFile =
                        serde_json::from_str(&enc.json).ffi()?;
                    matrix_sdk::ruma::events::room::MediaSource::Encrypted(Box::new(ef))
                } else {
                    matrix_sdk::ruma::events::room::MediaSource::Plain(info.mxc_uri.clone().into())
                };
                let req = MediaRequestParameters {
                    source,
                    format: MediaFormat::File,
                };
                let data = self
                    .core
                    .sdk
                    .media()
                    .get_media_content(&req, true)
                    .await
                    .ffi()?;
                write_cache_file(&dir, &out, &data)?;
                Ok(DownloadResult {
                    path: out.to_string_lossy().to_string(),
                    bytes: data.len() as u64,
                })
            })
        }
    }

    pub fn download_attachment_to_cache_file(
        &self,
        att: AttachmentInfo,
        filename_hint: Option<String>,
        progress: Option<Box<dyn ProgressObserver>>,
    ) -> Result<DownloadResult, FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg("file downloads not supported on web".into()));

        #[cfg(not(target_family = "wasm"))]
        {
            let dir = cache_dir(&self.store_dir);
            platform::ensure_dir(&dir);
            let identity = format!(
                "{}|{}",
                att.mxc_uri,
                att.encrypted
                    .as_ref()
                    .map(|enc| enc.json.as_str())
                    .unwrap_or_default()
            );
            let out = download_cache_file(&dir, &identity, filename_hint.as_deref(), "file.bin");
            if let Ok(meta) = std::fs::metadata(&out) {
                return Ok(DownloadResult {
                    path: out.to_string_lossy().to_string(),
                    bytes: meta.len(),
                });
            }

            RT.block_on(async {
                let source = if let Some(enc) = att.encrypted.as_ref() {
                    let ef: matrix_sdk::ruma::events::room::EncryptedFile =
                        serde_json::from_str(&enc.json).ffi()?;
                    MediaSource::Encrypted(Box::new(ef))
                } else {
                    MediaSource::Plain(att.mxc_uri.clone().into())
                };
                let req = MediaRequestParameters {
                    source,
                    format: MediaFormat::File,
                };
                let media = self.core.sdk.media();
                let mut request = media.get_media_content(&req, true);
                let progress_subscriber = progress
                    .as_ref()
                    .map(|_| request.subscribe_to_recv_progress());
                let result = match progress_subscriber {
                    Some(mut subscriber) => {
                        let mut fetch =
                            std::pin::pin!(std::future::IntoFuture::into_future(request));
                        loop {
                            tokio::select! {
                                result = &mut fetch => break result,
                                Some(update) = subscriber.next() => {
                                    if let Some(observer) = progress.as_ref() {
                                        observer.on_progress(
                                            update.current as u64,
                                            (update.total > 0).then_some(update.total as u64),
                                        );
                                    }
                                }
                            }
                        }
                    }
                    None => request.await,
                };
                let data = result.ffi()?;
                write_cache_file(&dir, &out, &data)?;
                Ok(DownloadResult {
                    path: out.to_string_lossy().to_string(),
                    bytes: data.len() as u64,
                })
            })
        }
    }

    pub fn fetch_notifications_since(
        &self,
        since_ts_ms: u64,
        max_rooms: u32,
        max_events: u32,
    ) -> Result<Vec<RenderedNotification>, FfiError> {
        RT.block_on(async {
            self.core.ensure_sync_service().await;
            let process_setup = {
                let g = self
                    .core
                    .sync_service
                    .lock()
                    .unwrap_or_else(|e| e.into_inner());
                if let Some(sync) = g.as_ref().cloned() {
                    NotificationProcessSetup::SingleProcess { sync_service: sync }
                } else {
                    NotificationProcessSetup::MultipleProcesses
                }
            };
            let nc = match NotificationClient::new(self.core.sdk.clone(), process_setup).await {
                Ok(v) => v,
                Err(e) => {
                    warn!("NotificationClient::new failed: {e:?}");
                    return Ok(vec![]);
                }
            };
            let mut out = Vec::new();
            for room in self
                .core
                .sdk
                .joined_rooms()
                .into_iter()
                .take(max_rooms as usize)
            {
                let rid = room.room_id().to_owned();
                let call_is_audio = crate::core::room_call_is_audio(&room);
                let Ok(tl) = room.timeline().await else {
                    continue;
                };
                let (items, _stream) = tl.subscribe().await;
                for it in items.iter().rev() {
                    let Some(ev) = it.as_event() else { continue };
                    let ts: u64 = ev.timestamp().0.into();
                    if ts <= since_ts_ms {
                        break;
                    }
                    let Some(eid_ref) = ev.event_id() else {
                        continue;
                    };
                    let status = match nc.get_notification(&rid, eid_ref).await {
                        Ok(s) => s,
                        Err(e) => {
                            warn!(room_id = %rid, event_id = %eid_ref, "notification lookup failed, skipping: {e:?}");
                            continue;
                        }
                    };
                    let NotificationStatus::Event(item) = status else {
                        continue;
                    };
                    let eid = eid_ref.to_owned();
                    if let Some(rendered) =
                        map_notification_item_to_rendered(&rid, &eid, &item, call_is_audio)
                    {
                        out.push(rendered);
                        if out.len() as u32 >= max_events {
                            return Ok(out);
                        }
                    }
                }
            }
            Ok(out)
        })
    }

    pub fn thumbnail_to_cache(
        &self,
        att: AttachmentInfo,
        width: u32,
        height: u32,
        use_crop: bool,
        animated: bool,
        max_bytes: u64,
    ) -> Result<String, FfiError> {
        use matrix_sdk::media::{MediaFormat, MediaRequestParameters, MediaThumbnailSettings};
        use ruma::events::room::MediaSource;

        let (source, format, name_key) = if let Some(enc) = att.thumbnail_encrypted.as_ref() {
            let ef: EncryptedFile = serde_json::from_str(&enc.json)
                .map_err(|e| FfiError::Msg(format!("thumb enc parse: {e}")))?;
            (
                MediaSource::Encrypted(Box::new(ef)),
                MediaFormat::File,
                enc.url.clone(),
            )
        } else if let Some(mxc) = att.thumbnail_mxc_uri.as_ref() {
            (
                MediaSource::Plain(mxc.clone().into()),
                MediaFormat::File,
                mxc.clone(),
            )
        } else if let Some(enc) = att.encrypted.as_ref() {
            // No thumbnail exists, so this pulls the whole original. Every other
            // branch is either a server-side thumbnail bounded by width/height or
            // a thumbnail file, so this is the only one worth capping.
            if let (Some(size), true) = (att.size_bytes, max_bytes > 0) {
                if size > max_bytes {
                    return Err(FfiError::Msg("media exceeds preview size limit".into()));
                }
            }
            let ef: EncryptedFile = serde_json::from_str(&enc.json)
                .map_err(|e| FfiError::Msg(format!("file enc parse: {e}")))?;
            (
                MediaSource::Encrypted(Box::new(ef)),
                MediaFormat::File,
                enc.url.clone(),
            )
        } else {
            // Plain primary mxc
            let settings = if use_crop {
                MediaThumbnailSettings::with_method(
                    matrix_sdk::ruma::api::client::media::get_content_thumbnail::v3::Method::Crop,
                    width.into(),
                    height.into(),
                )
            } else {
                MediaThumbnailSettings::new(width.into(), height.into())
            };
            let settings = MediaThumbnailSettings {
                animated,
                ..settings
            };
            let mxc = att.mxc_uri.clone();
            (
                MediaSource::Plain(mxc.clone().into()),
                MediaFormat::Thumbnail(settings),
                mxc,
            )
        };

        let req = MediaRequestParameters { source, format };

        let dir = cache_dir(&self.store_dir);
        platform::ensure_dir(&dir);
        let key = blake3::hash(
            format!(
                "{}-{}x{}-{}-{}",
                name_key, width, height, use_crop, animated
            )
            .as_bytes(),
        )
        .to_hex();
        let ext = att
            .mime
            .as_deref()
            .and_then(|m| m.split('/').nth(1))
            .filter(|e| !e.is_empty())
            .unwrap_or("jpg");
        let fname = format!(
            "thumb_{}_{}x{}{}.{ext}",
            &key[..16],
            width,
            height,
            if use_crop { "_crop" } else { "_scale" }
        );
        let out = dir.join(sanitize_filename(&fname));

        #[cfg(not(target_family = "wasm"))]
        {
            if out.metadata().map(|m| m.is_file() && m.len() > 0).unwrap_or(false) {
                return Ok(out.to_string_lossy().to_string());
            }
            if let Some(parent) = out.parent() {
                std::fs::create_dir_all(parent)?;
            }

            // use_cache=false for the same reason as in mxc_thumbnail_to_cache:
            // the file written below is this path's cache, and an SDK media
            // store error must not fail a fetch that already succeeded.
            let bytes = RT
                .block_on(async { self.core.sdk.media().get_media_content(&req, false).await })
                .or_else(|_e| {
                    // Fallback only when we asked for a server-side thumb of a plain mxc
                    if matches!(req.format, MediaFormat::Thumbnail(_)) {
                        let req_full = MediaRequestParameters {
                            source: req.source.clone(),
                            format: MediaFormat::File,
                        };
                        RT.block_on(async {
                            self.core
                                .sdk
                                .media()
                                .get_media_content(&req_full, false)
                                .await
                        })
                    } else {
                        Err(_e)
                    }
                })
                .map_err(|e| FfiError::Msg(format!("thumbnail fetch: {e}")))?;

            write_cache_file(&dir, &out, &bytes)?;
            Ok(out.to_string_lossy().to_string())
        }
        #[cfg(target_family = "wasm")]
        Err(FfiError::Msg(
            "thumbnail_to_cache: not supported on wasm".into(),
        ))
    }

    pub fn mxc_thumbnail_to_cache(
        &self,
        mxc_uri: String,
        width: u32,
        height: u32,
        crop: bool,
        animated: bool,
    ) -> Result<String, FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "mxc_thumbnail_to_cache: not supported on wasm".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        {
            let dir = cache_dir(&self.store_dir);
            platform::ensure_dir(&dir);
            let key = blake3::hash(format!("{mxc_uri}|{width}x{height}|{crop}|{animated}").as_bytes())
                .to_hex()
                .to_string();
            let stem = format!("mxc_thumb_{key}");
            for ext in ["gif", "webp", "tgs", "png", "jpg", "img"] {
                let cached = dir.join(format!("{stem}.{ext}"));
                if cached.metadata().map(|m| m.is_file() && m.len() > 0).unwrap_or(false) {
                    return Ok(cached.to_string_lossy().to_string());
                }
            }
            RT.block_on(async {
                let method = if crop {
                    matrix_sdk::ruma::api::client::media::get_content_thumbnail::v3::Method::Crop
                } else {
                    matrix_sdk::ruma::api::client::media::get_content_thumbnail::v3::Method::Scale
                };
                let settings = matrix_sdk::media::MediaThumbnailSettings {
                    animated,
                    ..matrix_sdk::media::MediaThumbnailSettings::with_method(
                        method,
                        UInt::from(width.max(1)),
                        UInt::from(height.max(1)),
                    )
                };
                let req = MediaRequestParameters {
                    source: MediaSource::Plain(mxc_uri.clone().into()),
                    format: MediaFormat::Thumbnail(settings),
                };
                // use_cache=false: the files written below are this path's cache.
                // The SDK media store must not gate avatars on its own health —
                // a store error while reading or recording a successful fetch
                // would otherwise fail every avatar until the store recovers.
                let bytes = match self.core.sdk.media().get_media_content(&req, false).await {
                    Ok(b) => b,
                    Err(thumb_err) => {
                        // Federated or thumbnail-hostile media frequently has no
                        // server-side thumb, so fall back to the original exactly
                        // like `thumbnail_to_cache` does.
                        let full = MediaRequestParameters {
                            source: MediaSource::Plain(mxc_uri.clone().into()),
                            format: MediaFormat::File,
                        };
                        match self.core.sdk.media().get_media_content(&full, false).await {
                            Ok(b) => b,
                            Err(full_err) => {
                                if matches!(
                                    full_err.client_api_error_kind(),
                                    Some(matrix_sdk::ruma::api::error::ErrorKind::NotFound)
                                ) {
                                    return Err(FfiError::NotFound);
                                }
                                return Err(FfiError::Msg(thumb_err.to_string()));
                            }
                        }
                    }
                };
                let ext = sniff_image_extension(&bytes);
                let out = dir.join(format!("{stem}.{ext}"));
                write_cache_file(&dir, &out, &bytes)?;
                Ok(out.to_string_lossy().to_string())
            })
        }
    }

    /// Original image media for an avatar, not a server-side thumbnail:
    /// thumbnails rasterize animated GIF/WebP avatars into a still frame.
    pub fn mxc_original_to_cache(&self, mxc_uri: String) -> Result<String, FfiError> {
        #[cfg(target_family = "wasm")]
        return Err(FfiError::Msg(
            "mxc_original_to_cache: not supported on wasm".into(),
        ));
        #[cfg(not(target_family = "wasm"))]
        {
            let dir = cache_dir(&self.store_dir);
            platform::ensure_dir(&dir);
            let key = blake3::hash(mxc_uri.as_bytes()).to_hex().to_string();
            let stem = format!("mxc_full_{key}");
            for ext in ["gif", "webp", "tgs", "png", "jpg", "img"] {
                let cached = dir.join(format!("{stem}.{ext}"));
                if cached.metadata().map(|m| m.is_file() && m.len() > 0).unwrap_or(false) {
                    return Ok(cached.to_string_lossy().to_string());
                }
            }
            RT.block_on(async {
                let req = MediaRequestParameters {
                    source: MediaSource::Plain(mxc_uri.clone().into()),
                    format: MediaFormat::File,
                };
                let bytes = self
                    .core
                    .sdk
                    .media()
                    .get_media_content(&req, false)
                    .await
                    .map_err(|e| FfiError::Msg(format!("mxc original fetch: {e}")))?;
                if bytes.len() > MAX_AVATAR_MEDIA_BYTES {
                    return Err(FfiError::Msg("avatar media is too large".into()));
                }
                let out = dir.join(format!("{stem}.{}", sniff_image_extension(&bytes)));
                write_cache_file(&dir, &out, &bytes)?;
                Ok(out.to_string_lossy().to_string())
            })
        }
    }

    pub fn media_cache_overview(&self) -> MediaCacheOverview {
        let dir = cache_dir(&self.store_dir);
        let thumbnail_bytes = if dir.exists() {
            std::fs::read_dir(&dir)
                .map(|entries| {
                    entries
                        .flatten()
                        .filter_map(|e| e.metadata().ok())
                        .filter(|m| m.is_file())
                        .map(|m| m.len())
                        .sum()
                })
                .unwrap_or(0)
        } else {
            0
        };

        #[cfg(target_family = "wasm")]
        let store_bytes = None;
        #[cfg(not(target_family = "wasm"))]
        let store_bytes = RT
            .block_on(async {
                let guard = self.core.sdk.media_store().lock().await.ok()?;
                guard.get_size().await.ok().flatten()
            })
            .map(|bytes| bytes as u64);

        #[cfg(target_family = "wasm")]
        let event_bytes = None;
        #[cfg(not(target_family = "wasm"))]
        let event_bytes = RT
            .block_on(async {
                let state = self.core.sdk.event_cache_store().lock().await.ok()?;
                let store = match state {
                    EventCacheStoreLockState::Clean(store)
                    | EventCacheStoreLockState::Dirty(store) => store,
                };
                store.get_size().await.ok().flatten()
            })
            .map(|bytes| bytes as u64);

        MediaCacheOverview {
            store_bytes,
            thumbnail_bytes,
            event_bytes,
        }
    }

    pub fn room_storage_usage(&self, room_id: String) -> Result<RoomStorageUsage, FfiError> {
        #[cfg(target_family = "wasm")]
        return Ok(RoomStorageUsage { messages: 0, files: 0, bytes: 0 });

        #[cfg(not(target_family = "wasm"))]
        {
            let rid = OwnedRoomId::try_from(room_id).ffi()?;
            let Ok(state) = RT.block_on(self.core.sdk.event_cache_store().lock()) else {
                return Ok(RoomStorageUsage { messages: 0, files: 0, bytes: 0 });
            };
            let store = match state {
                EventCacheStoreLockState::Clean(store)
                | EventCacheStoreLockState::Dirty(store) => store,
            };
            let media = RT.block_on(collect_room_media(&*store, &rid))?;
            let uris = media_store_uris(media.uris.iter().map(|(uri, _)| uri.as_str()));

            Ok(RoomStorageUsage {
                messages: media.messages,
                files: media.files,
                bytes: RT
                    .block_on(media_sizes_of(&self.core.sdk, &uris))
                    .into_iter()
                    .map(|(_, size)| size)
                    .sum(),
            })
        }
    }

    pub fn media_type_metrics(&self) -> MediaTypeMetrics {
        #[cfg(target_family = "wasm")]
        return MediaTypeMetrics::default();

        #[cfg(not(target_family = "wasm"))]
        {
            use matrix_sdk::MediaType;

            let metrics = RT
                .block_on(self.core.sdk.media_metrics())
                .unwrap_or_default();
            let mut usage = MediaTypeMetrics::default();

            for (media_type, media_usage) in metrics.by_type {
                let target = match media_type {
                    MediaType::Image => &mut usage.images,
                    MediaType::Video => &mut usage.videos,
                    MediaType::Audio => &mut usage.audio,
                    MediaType::File => &mut usage.files,
                    MediaType::Other => &mut usage.other,
                };
                target.count += media_usage.count;
                target.size += media_usage.size;
            }

            usage
        }
    }

    pub fn clear_room_media(&self, room_id: String) -> Result<(), FfiError> {
        #[cfg(target_family = "wasm")]
        return Ok(());

        #[cfg(not(target_family = "wasm"))]
        {
            let rid = OwnedRoomId::try_from(room_id).ffi()?;
            let Ok(state) = RT.block_on(self.core.sdk.event_cache_store().lock()) else {
                return Ok(());
            };
            let store = match state {
                EventCacheStoreLockState::Clean(store)
                | EventCacheStoreLockState::Dirty(store) => store,
            };
            let uris = media_store_uris(
                RT.block_on(collect_room_media(&*store, &rid))?
                    .uris
                    .iter()
                    .map(|(uri, _)| uri.as_str()),
            );
            drop(store);

            RT.block_on(async {
                let media = self.core.sdk.media();
                for uri in &uris {
                    media.remove_media_content_for_uri(uri).await.ffi()?;
                }
                Ok(())
            })
        }
    }

    pub fn media_items(
        &self,
        room_id: Option<String>,
        kind: Option<String>,
    ) -> Result<Vec<MediaItem>, FfiError> {
        #[cfg(target_family = "wasm")]
        return Ok(Vec::new());

        #[cfg(not(target_family = "wasm"))]
        {
            let room_id = match room_id {
                Some(room_id) => Some(OwnedRoomId::try_from(room_id).ffi()?),
                None => None,
            };
            let kind = kind.as_deref().and_then(MediaKind::from_str);
            RT.block_on(collect_media_items(
                &self.core.sdk,
                room_id.as_deref(),
                kind,
            ))
        }
    }

    pub fn clear_media_items(&self, uris: Vec<String>) -> Result<(), FfiError> {
        #[cfg(target_family = "wasm")]
        return Ok(());

        #[cfg(not(target_family = "wasm"))]
        {
            RT.block_on(clear_media_uris(&self.core.sdk, &uris))
        }
    }

    pub fn clear_media_type(&self, kind: String) -> Result<(), FfiError> {
        #[cfg(target_family = "wasm")]
        return Ok(());

        #[cfg(not(target_family = "wasm"))]
        {
            let Some(kind) = MediaKind::from_str(&kind) else {
                return Ok(());
            };
            RT.block_on(clear_media_type_for(&self.core.sdk, kind))
        }
    }

    pub fn clear_media_above_size(&self, min_size: u64) -> Result<(), FfiError> {
        #[cfg(target_family = "wasm")]
        return Ok(());

        #[cfg(not(target_family = "wasm"))]
        {
            RT.block_on(clear_media_above_size_for(&self.core.sdk, min_size))
        }
    }

    pub fn clear_media_cache(&self) -> Result<(), FfiError> {
        let dir = cache_dir(&self.store_dir);
        if dir.exists() {
            std::fs::remove_dir_all(&dir).ffi()?;
            std::fs::create_dir_all(&dir).ffi()?;
        }

        #[cfg(target_family = "wasm")]
        return Ok(());

        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async { wipe_media_cache(&self.core.sdk).await.ffi() })
    }

    pub fn run_media_cache_maintenance(&self) -> Result<(), FfiError> {
        #[cfg(target_family = "wasm")]
        return Ok(());

        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async { self.core.sdk.media().clean().await.ffi() })
    }

    pub fn media_retention_policy(&self) -> Option<MediaRetentionPolicyInfo> {
        #[cfg(target_family = "wasm")]
        return None;

        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async { read_media_policy(&self.core.sdk).await.ok() })
    }

    pub fn set_media_retention_policy(
        &self,
        policy: MediaRetentionPolicyInfo,
    ) -> Result<(), FfiError> {
        #[cfg(target_family = "wasm")]
        return Ok(());

        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async {
            apply_media_policy(
                &self.core.sdk,
                policy.max_cache_size_bytes,
                policy.max_file_size_bytes,
                policy.last_access_expiry_days,
            )
            .await
            .ffi()
        })
    }

    pub fn clear_media_cache_older_than(&self, days: u64) -> Result<(), FfiError> {
        let dir = cache_dir(&self.store_dir);
        if dir.exists() {
            let cutoff = SystemTime::now().checked_sub(Duration::from_secs(days.min(3650) * 86_400));
            if let (Some(cutoff), Ok(entries)) = (cutoff, std::fs::read_dir(&dir)) {
                for entry in entries.flatten() {
                    let stale = entry
                        .metadata()
                        .and_then(|metadata| metadata.modified())
                        .map(|modified| modified < cutoff)
                        .unwrap_or(false);
                    if stale && entry.file_type().map(|kind| kind.is_file()).unwrap_or(false) {
                        std::fs::remove_file(entry.path()).ok();
                    }
                }
            }
        }

        #[cfg(target_family = "wasm")]
        return Ok(());

        #[cfg(not(target_family = "wasm"))]
        RT.block_on(async { expire_media_cache(&self.core.sdk, days).await.ffi() })
    }

    pub fn set_auto_download_rules(&self, rules: MediaAutoDownloadRules) {
        self.auto_download.set_rules(rules);
    }

    pub fn set_auto_download_network(&self, metered: bool, roaming: bool) {
        self.auto_download.set_network(metered, roaming);
    }

    pub fn start_device_verification(
        &self,
        device_id: String,
        listener: Box<dyn VerifEventListener>,
    ) -> String {
        let lis: Arc<dyn VerifEventListener> = Arc::from(listener);
        match RT.block_on(self.core.start_device_verification(device_id)) {
            Ok((flow_id, request)) => {
                self.spawn_verif_drive(
                    crate::verification_flow::drive_verification_request(request, true),
                    lis,
                );
                flow_id
            }
            Err(e) => {
                lis.on_event(crate::verification_flow::error_json(e.to_string()));
                String::new()
            }
        }
    }

    pub fn start_user_verification(
        &self,
        user_id: String,
        listener: Box<dyn VerifEventListener>,
    ) -> String {
        let lis: Arc<dyn VerifEventListener> = Arc::from(listener);
        match RT.block_on(self.core.start_user_verification(user_id)) {
            Ok((flow_id, request)) => {
                self.spawn_verif_drive(
                    crate::verification_flow::drive_verification_request(request, true),
                    lis,
                );
                flow_id
            }
            Err(e) => {
                lis.on_event(crate::verification_flow::error_json(e.to_string()));
                String::new()
            }
        }
    }

    pub fn accept_and_observe_verification(
        &self,
        flow_id: String,
        other_user_id: String,
        listener: Box<dyn VerifEventListener>,
    ) -> bool {
        let lis: Arc<dyn VerifEventListener> = Arc::from(listener);
        match RT.block_on(self.core.observation_request(flow_id, other_user_id)) {
            Ok(request) => {
                self.spawn_verif_drive(
                    crate::verification_flow::drive_incoming_verification(request),
                    lis,
                );
                true
            }
            Err(e) => {
                lis.on_event(crate::verification_flow::error_json(e.to_string()));
                false
            }
        }
    }

    pub fn stop_sync(&self) {
        let svc = self
            .core
            .sync_service
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .cloned();
        if let Some(svc) = svc {
            let _ = RT.block_on(async move {
                svc.stop().await;
            });
        }
    }

    pub fn shutdown(&self) {
        self.shutdown_inner();
    }
}

impl Client {
    fn track_task(&self, handle: tokio::task::JoinHandle<()>) {
        self.guards
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push(handle);
    }

    fn spawn_verif_drive<F, S>(&self, build: F, listener: Arc<dyn VerifEventListener>)
    where
        F: futures_util::Future<Output = S> + SpawnBound + 'static,
        S: futures_util::Stream<Item = crate::verification_flow::VerifEvent> + SpawnBound + 'static,
    {
        let h = spawn_task!(async move {
            let stream = build.await;
            crate::verification_flow::drive_and_emit(stream, move |json| {
                listener.on_event(json.to_string());
            })
            .await;
        });
        self.track_task(h);
    }

    fn shutdown_inner(&self) {
        for h in self
            .guards
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .drain(..)
        {
            h.abort();
        }
        abort_all_subs!(self;
            timeline_subs, typing_subs, connection_subs, inbox_subs,
            receipts_subs, room_list_subs, call_subs, live_location_subs,
            beacon_subs, recovery_state_subs, backup_state_subs,
            total_unread_subs, account_data_subs, room_state_subs, retention_subs,
            widget_driver_tasks, widget_recv_tasks
        );
        self.timeline_sub_rooms
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        self.thread_timeline_subs
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        self.timeline_rooms
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        self.core.timeline_mgr.clear();
        #[cfg(not(target_family = "wasm"))]
        {
            if let Some(task) = self
                .qr
                .login_task
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .take()
            {
                task.abort();
            }
            if let Some(task) = self
                .qr
                .grant_task
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .take()
            {
                task.abort();
            }
        }
    }

    async fn persist_current_session(client: &Client) {
        platform::build_and_persist_session(&client.core.sdk, &client.store_dir).await;
    }
}

impl Drop for Client {
    fn drop(&mut self) {
        self.shutdown_inner();
    }
}

pub(crate) fn build_unstable_poll_content(
    def: &PollDefinition,
) -> Result<NewUnstablePollStartEventContent, FfiError> {
    let kind = match def.kind {
        PollKind::Disclosed => RumaPollKind::Disclosed,
        PollKind::Undisclosed => RumaPollKind::Undisclosed,
    };
    let answers: Vec<UnstablePollAnswer> = def
        .answers
        .iter()
        .enumerate()
        .map(|(i, text)| UnstablePollAnswer::new(format!("{i}"), text))
        .collect();
    let poll_answers = UnstablePollAnswers::try_from(answers).ffi()?;
    let mut block = UnstablePollStartContentBlock::new(&def.question, poll_answers);
    block.kind = kind;
    block.max_selections = UInt::try_from(def.max_selections as u64).unwrap_or(UInt::from(1u32));
    Ok(NewUnstablePollStartEventContent::new(block))
}

fn map_sender_profile(
    _sender_mxid: &ruma::UserId,
    details: &TimelineDetails<matrix_sdk_ui::timeline::Profile>,
) -> (Option<String>, Option<String>) {
    match details {
        TimelineDetails::Ready(p) => (
            p.display_name.clone(),
            p.avatar_url.as_ref().map(|u| u.to_string()),
        ),
        _ => {
            // No profile yet (Unavailable/Pending/Error)
            // Return None so Kotlin can fall back to localpart formatting if it wants
            (None, None)
        }
    }
}

fn extract_reactions(item: &EventTimelineItem, me: &str) -> Vec<ReactionSummary> {
    use matrix_sdk_ui::timeline::EventSendState;
    let mut reactions = Vec::new();
    for (key, senders) in item.reactions().iter() {
        let live_senders: Vec<_> = senders
            .iter()
            .filter(|(_, info)| {
                !matches!(info.send_state, Some(EventSendState::SendingFailed { .. }))
            })
            .collect();
        if live_senders.is_empty() {
            continue;
        }
        let count = live_senders.len() as u32;
        let me_reacted = live_senders.iter().any(|(sender, _)| sender.as_str() == me);
        let user_ids: Vec<String> = live_senders
            .iter()
            .take(3)
            .map(|(u, _)| u.to_string())
            .collect();
        reactions.push(ReactionSummary {
            key: key.clone(),
            count,
            mine: me_reacted,
            user_ids,
        });
    }
    reactions
}

fn extract_sticker_info(sticker_event: &matrix_sdk_ui::timeline::Sticker) -> StickerInfo {
    let content = sticker_event.content();
    let info = &content.info;
    let (mxc_uri, encrypted) = match &content.source {
        matrix_sdk::ruma::events::sticker::StickerMediaSource::Plain(url) => {
            (url.to_string(), None)
        }
        matrix_sdk::ruma::events::sticker::StickerMediaSource::Encrypted(file) => {
            (file.url.to_string(), Some(enc_to_record(file)))
        }
        _ => (String::new(), None),
    };
    let (thumbnail_mxc_uri, thumbnail_encrypted) = match &info.thumbnail_source {
        Some(matrix_sdk::ruma::events::room::MediaSource::Plain(url)) => {
            (Some(url.to_string()), None)
        }
        Some(matrix_sdk::ruma::events::room::MediaSource::Encrypted(file)) => {
            (Some(file.url.to_string()), Some(enc_to_record(file)))
        }
        None => (None, None),
    };

    StickerInfo {
        mxc_uri,
        mime: info.mimetype.clone(),
        size_bytes: info.size.map(|value| value.try_into().unwrap_or(0)),
        width: info.width.map(|value| value.try_into().unwrap_or(0)),
        height: info.height.map(|value| value.try_into().unwrap_or(0)),
        thumbnail_mxc_uri,
        encrypted,
        thumbnail_encrypted,
        is_animated: info.is_animated,
        blurhash: info.blurhash.clone(),
    }
}

// MSC2530 leaves `body` holding the filename when no caption was typed, so a
// filename is not a caption. Mirrors AttachmentInfo.captionOr in Kotlin.
fn media_caption(info: Option<&AttachmentInfo>, body: &str) -> Option<String> {
    let text = body.trim();
    let name = info?.file_name.as_deref()?.trim();
    (!text.is_empty() && text != name).then(|| text.to_owned())
}

fn map_reply_preview(
    ev: &matrix_sdk_ui::timeline::EmbeddedEvent,
    me: &str,
) -> Option<ReplyPreview> {
    let content = &ev.content;
    match content {
        TimelineItemContent::MsgLike(ml) => match &ml.kind {
            MsgLikeKind::Message(msg) => {
                use matrix_sdk::ruma::events::room::message::MessageType;

                let attachment = extract_attachment(msg.msgtype());
                let is_voice = attachment
                    .as_ref()
                    .and_then(|info| info.is_voice)
                    .unwrap_or(false)
                    || matches!(msg.msgtype(), MessageType::Audio(content) if content.voice.is_some());
                let kind = match msg.msgtype() {
                    MessageType::Image(_) => ReplyPreviewKind::Image,
                    MessageType::Video(_) => ReplyPreviewKind::Video,
                    MessageType::Audio(_) if is_voice => ReplyPreviewKind::Voice,
                    MessageType::Audio(_) => ReplyPreviewKind::Audio,
                    MessageType::File(_) => ReplyPreviewKind::File,
                    MessageType::Location(_) => ReplyPreviewKind::Location,
                    _ => ReplyPreviewKind::Text,
                };
                let body = reply_body(msg.body(), ml.in_reply_to.is_some());
                let body = body.trim();
                let text = if is_voice {
                    Some("Voice message".to_owned())
                } else if matches!(kind, ReplyPreviewKind::Location) {
                    Some("Shared location".to_owned())
                } else if matches!(
                    kind,
                    ReplyPreviewKind::Image | ReplyPreviewKind::Video | ReplyPreviewKind::Audio
                ) {
                    // A filename only identifies a file attachment; for media it is
                    // just the caption-less body.
                    media_caption(attachment.as_ref(), body).or_else(|| {
                        Some(
                            match kind {
                                ReplyPreviewKind::Video => "Video",
                                ReplyPreviewKind::Audio => "Audio",
                                _ => "Image",
                            }
                            .to_owned(),
                        )
                    })
                } else if !body.is_empty() {
                    Some(body.to_owned())
                } else {
                    attachment
                        .as_ref()
                        .and_then(|info| {
                            info.file_name
                                .clone()
                                .filter(|name| !name.trim().is_empty())
                        })
                        .or_else(|| {
                            Some(
                                match kind {
                                    ReplyPreviewKind::Image => "Image",
                                    ReplyPreviewKind::Video => "Video",
                                    ReplyPreviewKind::Audio => "Audio",
                                    ReplyPreviewKind::File => "File",
                                    ReplyPreviewKind::Location => "Shared location",
                                    _ => "Message",
                                }
                                .to_owned(),
                            )
                        })
                };
                Some(ReplyPreview {
                    kind,
                    text,
                    attachment,
                    sticker: None,
                })
            }
            MsgLikeKind::Poll(poll) => Some(ReplyPreview {
                kind: ReplyPreviewKind::Poll,
                text: Some(map_poll_state(poll, me).question),
                attachment: None,
                sticker: None,
            }),
            MsgLikeKind::Sticker(sticker) => Some(ReplyPreview {
                kind: ReplyPreviewKind::Sticker,
                text: None,
                attachment: None,
                sticker: Some(extract_sticker_info(sticker)),
            }),
            MsgLikeKind::LiveLocation(_) => Some(ReplyPreview {
                kind: ReplyPreviewKind::LiveLocation,
                text: Some("Shared live location".to_owned()),
                attachment: None,
                sticker: None,
            }),
            MsgLikeKind::Redacted => Some(ReplyPreview {
                kind: ReplyPreviewKind::Redacted,
                text: Some("Message deleted".to_owned()),
                attachment: None,
                sticker: None,
            }),
            MsgLikeKind::UnableToDecrypt(_) => Some(ReplyPreview {
                kind: ReplyPreviewKind::Encrypted,
                text: Some("Unable to decrypt this message".to_owned()),
                attachment: None,
                sticker: None,
            }),
            MsgLikeKind::Other(_) => Some(ReplyPreview {
                kind: ReplyPreviewKind::Unsupported,
                text: Some("Unsupported event".to_owned()),
                attachment: None,
                sticker: None,
            }),
        },
        TimelineItemContent::CallInvite => Some(ReplyPreview {
            kind: ReplyPreviewKind::Call,
            text: Some("Call".to_owned()),
            attachment: None,
            sticker: None,
        }),
        TimelineItemContent::RtcNotification { call_intent, .. } => {
            let (kind, text) = match call_intent {
                Some(CallIntent::Video) => (ReplyPreviewKind::VideoCall, "Video call"),
                Some(CallIntent::Audio) => (ReplyPreviewKind::VoiceCall, "Voice call"),
                Some(_) | None => (ReplyPreviewKind::Call, "Call"),
            };
            Some(ReplyPreview {
                kind,
                text: Some(text.to_owned()),
                attachment: None,
                sticker: None,
            })
        }
        TimelineItemContent::MembershipChange(change) => Some(ReplyPreview {
            kind: ReplyPreviewKind::Unsupported,
            text: Some(render_membership_change_text(
                &profile_display_name(&ev.sender, &ev.sender_profile),
                !me.is_empty() && ev.sender.as_str() == me,
                change,
                me,
            )),
            attachment: None,
            sticker: None,
        }),
        TimelineItemContent::ProfileChange(change) => {
            let subject = if change.user_id().as_str() == ev.sender.as_str() {
                profile_display_name(&ev.sender, &ev.sender_profile)
            } else {
                change.user_id().localpart().to_string()
            };
            Some(ReplyPreview {
                kind: ReplyPreviewKind::Unsupported,
                text: Some(render_profile_change_text(
                    &subject,
                    change.user_id().as_str() == me,
                    change,
                )),
                attachment: None,
                sticker: None,
            })
        }
        TimelineItemContent::OtherState(state) => {
            let text = render_other_state_text(
                &profile_display_name(&ev.sender, &ev.sender_profile),
                !me.is_empty() && ev.sender.as_str() == me,
                state.content(),
            );
            Some(ReplyPreview {
                kind: ReplyPreviewKind::Unsupported,
                text: Some(if text.is_empty() {
                    format!("State updated: {}", state.content().event_type())
                } else {
                    text
                }),
                attachment: None,
                sticker: None,
            })
        }
        _ => None,
    }
}

const UNSUPPORTED_EVENT_BODY: &str = "Unsupported event";

fn pending_send_state(state: Option<&EventSendState>) -> Option<SendState> {
    state.map(|state| match state {
        EventSendState::NotSentYet { .. } => SendState::Sending,
        EventSendState::SendingFailed { .. } => SendState::Failed,
        EventSendState::Sent { .. } => SendState::Sent,
    })
}

fn has_fallback_thread_relation(raw: &Raw<AnySyncTimelineEvent>) -> bool {
    let Ok(event) = serde_json::to_value(raw) else {
        return false;
    };
    let Some(relation) = event
        .get("content")
        .and_then(|content| content.get("m.relates_to"))
    else {
        return false;
    };
    let is_thread = matches!(
        relation.get("rel_type").and_then(|rel_type| rel_type.as_str()),
        Some("m.thread") | Some("io.element.thread")
    );
    is_thread
        && relation
            .get("is_falling_back")
            .and_then(|is_fallback| is_fallback.as_bool())
            .unwrap_or(false)
}

fn map_timeline_event(
    ev: &EventTimelineItem,
    room_id: &str,
    item_id: Option<&str>,
    me: &str,
) -> Option<MessageEvent> {
    let ts: u64 = ev.timestamp().0.into();

    let direct_event_id = ev.event_id().map(|e| e.to_string());

    let raw_json = ev.latest_json().and_then(|j| {
        let mut buf = String::new();
        let _ = serde_json::to_string(&*j).map(|s| buf = s);
        if buf.is_empty() { None } else { Some(buf) }
    });

    let thread_reply_is_fallback = ev
        .original_json()
        .is_some_and(has_fallback_thread_relation);

    let edit_send_state = pending_send_state(ev.edit_send_state());
    let redaction_send_state = pending_send_state(ev.redaction_send_state());

    let sdk_send_state = ev.send_state();
    let (send_state, event_id_from_send_state) = match sdk_send_state {
        Some(EventSendState::NotSentYet { .. }) => (Some(SendState::Sending), None),
        Some(EventSendState::SendingFailed { .. }) => (Some(SendState::Failed), None),
        Some(EventSendState::Sent { event_id }) => {
            (Some(SendState::Sent), Some(event_id.to_string()))
        }
        None => {
            if direct_event_id.is_some() {
                (Some(SendState::Sent), None)
            } else {
                (Some(SendState::Sending), None)
            }
        }
    };

    let event_id = direct_event_id
        .clone()
        .or(event_id_from_send_state)
        .unwrap_or_default();

    let txn_id = ev.transaction_id().map(|t| t.to_string());

    let item_id_str = item_id
        .map(|s| s.to_string())
        .unwrap_or_else(|| match ev.identifier() {
            TimelineEventItemId::EventId(e) => e.to_string(),
            TimelineEventItemId::TransactionId(t) => t.to_string(),
        });

    let mut reply_to_event_id: Option<String> = None;
    let mut reply_to_sender: Option<String> = None;
    let mut reply_to_body: Option<String> = None;
    let mut reply_preview: Option<ReplyPreview> = None;
    let mut attachment: Option<AttachmentInfo> = None;
    let mut sticker: Option<StickerInfo> = None;
    let thread_root_event_id = ev.content().thread_root().map(|id| id.to_string());
    let thread_reply_count = match ev.content() {
        TimelineItemContent::MsgLike(content) => {
            content.thread_summary.as_ref().map(|summary| summary.num_replies)
        }
        _ => None,
    };
    let body: String;
    let mut formatted_body: Option<String> = None;
    let mut is_edited = false;
    let mut poll_data: Option<PollData> = None;
    let mut reply_to_sender_display_name: Option<String> = None;
    let mut event_type = EventType::Message;
    let content = ev.content();
    let is_redacted = content.is_redacted();
    let redacted_at_ms = if is_redacted {
        raw_json.as_deref().and_then(redacted_at_ms_of)
    } else {
        None
    };
    let mut state_event_type: Option<String> = None;
    let mut call_type: Option<String> = None;
    let mut call_declined = false;
    let mut live_location: Option<LiveLocationEvent> = None;
    let mut mentioned_user_ids: Vec<String> = Vec::new();
    let mut mentions_room = false;

    #[allow(unreachable_patterns)]
    match content {
        TimelineItemContent::MsgLike(ml) => {
            if let Some(details) = &ml.in_reply_to {
                reply_to_event_id = Some(details.event_id.to_string());
                if let TimelineDetails::Ready(embed) = &details.event {
                    reply_to_sender = Some(embed.sender.to_string());

                    let (dn, _av) = map_sender_profile(&embed.sender, &embed.sender_profile);
                    reply_to_sender_display_name = dn;

                    reply_preview = map_reply_preview(embed, me);
                    reply_to_body = reply_preview
                        .as_ref()
                        .and_then(|preview| preview.text.clone());
                }
            }

            match &ml.kind {
                MsgLikeKind::Message(msg) => {
                    if is_verification_request(msg.msgtype()) {
                        return None;
                    }
                    if let Some(mentions) = msg.mentions() {
                        mentioned_user_ids =
                            mentions.user_ids.iter().map(|id| id.to_string()).collect();
                        mentions_room = mentions.room;
                    }
                    attachment = extract_attachment(msg.msgtype());
                    is_edited = msg.is_edited();
                    let raw = msg.body();
                    body = reply_body(raw, reply_to_event_id.is_some());

                    use matrix_sdk::ruma::events::room::message::MessageType;
                    match msg.msgtype() {
                        MessageType::Text(c) => {
                            formatted_body = c.formatted.as_ref().map(|f| f.body.clone());
                        }
                        MessageType::Notice(c) => {
                            formatted_body = c.formatted.as_ref().map(|f| f.body.clone());
                        }
                        MessageType::Emote(c) => {
                            formatted_body = c.formatted.as_ref().map(|f| f.body.clone());
                            event_type = EventType::Emote;
                        }
                        MessageType::Image(c) => {
                            formatted_body = c.formatted_caption().map(|f| f.body.clone());
                        }
                        MessageType::Video(c) => {
                            formatted_body = c.formatted_caption().map(|f| f.body.clone());
                        }
                        MessageType::File(c) => {
                            formatted_body = c.formatted_caption().map(|f| f.body.clone());
                        }
                        MessageType::Audio(c) => {
                            formatted_body = c.formatted_caption().map(|f| f.body.clone());
                        }
                        MessageType::Location(loc) => {
                            event_type = EventType::Location;
                            live_location = Some(LiveLocationEvent {
                                user_id: ev.sender().to_string(),
                                geo_uri: loc.geo_uri.clone(),
                                ts_ms: 0,
                                is_live: false,
                                beacon_info_event_id: String::new(),
                            });
                        }
                        _ => {}
                    }
                    if reply_to_event_id.is_some() {
                        formatted_body =
                            formatted_body.map(|html| strip_reply_fallback_html(&html));
                    }
                }
                MsgLikeKind::Poll(poll_state) => {
                    let data = map_poll_state(poll_state, me);
                    body = data.question.clone();
                    poll_data = Some(data);
                    event_type = EventType::Poll;
                }
                MsgLikeKind::Sticker(sticker_event) => {
                    let content = sticker_event.content();
                    body = match content.body.trim() {
                        "" => "Sent a sticker".to_owned(),
                        alt => alt.to_owned(),
                    };
                    event_type = EventType::Sticker;
                    sticker = Some(extract_sticker(content));
                }
                MsgLikeKind::LiveLocation(ll_state) => {
                    event_type = EventType::LiveLocation;
                    let beacon_info_event_id = direct_event_id.clone().unwrap_or_default();
                    if let Some(beacon) = ll_state.latest_location() {
                        live_location = Some(LiveLocationEvent {
                            user_id: ev.sender().to_string(),
                            geo_uri: beacon.geo_uri().to_owned(),
                            ts_ms: beacon.ts().0.into(),
                            is_live: ll_state.is_live(),
                            beacon_info_event_id,
                        });
                        body = format!("{} shared live location", sender_display_name(ev));
                    } else {
                        live_location = Some(LiveLocationEvent {
                            user_id: ev.sender().to_string(),
                            geo_uri: String::new(),
                            ts_ms: 0,
                            is_live: ll_state.is_live(),
                            beacon_info_event_id,
                        });
                        body = format!("{} started sharing live location", sender_display_name(ev));
                    }
                }
                _ => {
                    body = render_msg_like(ev, ml);
                }
            }
        }
        TimelineItemContent::MembershipChange(_) => {
            body = render_timeline_text(ev, me);
            event_type = EventType::MembershipChange;
        }
        TimelineItemContent::ProfileChange(_) => {
            body = render_timeline_text(ev, me);
            event_type = EventType::ProfileChange;
        }
        TimelineItemContent::OtherState(state) => {
            body = render_timeline_text(ev, me);
            event_type = map_other_state_type(state);
            state_event_type = Some(state.content().event_type().to_string());
        }
        TimelineItemContent::CallInvite => {
            body = String::new();
            event_type = EventType::CallInvite;
        }
        TimelineItemContent::RtcNotification { call_intent, declined_by, .. } => {
            call_type = match call_intent {
                Some(CallIntent::Video) => Some("video".to_owned()),
                Some(CallIntent::Audio) => Some("audio".to_owned()),
                Some(_) | None => None,
            };
            call_declined = !declined_by.is_empty();
            body = match call_intent {
                Some(CallIntent::Video) => "Video Call started".to_string(),
                Some(CallIntent::Audio) => "Audio Call started".to_string(),
                Some(_) | None => "Call started".to_string(),
            };
            event_type = EventType::CallNotification;
        }
        TimelineItemContent::FailedToParseMessageLike { .. }
        | TimelineItemContent::FailedToParseState { .. } => {
            body = UNSUPPORTED_EVENT_BODY.to_owned();
            event_type = EventType::Unsupported;
        }
        _ => {
            body = render_timeline_text(ev, me);
        }
    }

    // `m.sticker` and attachments routinely carry an empty `body` (it is only
    // alt text), yet the media is the whole message. Dropping the event here
    // also shortens the mapped list, since callers `filter_map` over it.
    if body.trim().is_empty() && sticker.is_none() && attachment.is_none() && poll_data.is_none() {
        return None;
    }

    let (sender_display_name, sender_avatar_url) =
        map_sender_profile(ev.sender(), ev.sender_profile());

    let reactions = extract_reactions(ev, me);

    let shield = map_shield(ev);
    let send_failure = match send_state {
        Some(SendState::Failed) => Some(map_send_failure(ev)),
        _ => None,
    };
    let utd = map_utd(ev);
    let read_receipts = ev
        .read_receipts()
        .iter()
        .filter(|(user_id, _)| user_id.as_str() != me)
        .map(|(user_id, receipt)| ReadReceiptUser {
            user_id: user_id.to_string(),
            ts_ms: receipt.ts.map(|t| t.0.into()),
        })
        .collect();

    let delay_id = raw_json.as_deref().and_then(delay_id_of);

    Some(MessageEvent {
        item_id: item_id_str,
        event_id,
        room_id: room_id.to_string(),
        sender: ev.sender().to_string(),
        sender_display_name,
        sender_avatar_url,
        body,
        formatted_body,
        mentioned_user_ids,
        mentions_room,
        timestamp_ms: ts,
        send_state,
        edit_send_state,
        redaction_send_state,
        txn_id,
        reply_to_event_id,
        reply_to_sender,
        reply_to_sender_display_name,
        reply_to_body,
        reply_preview,
        attachment,
        sticker,
        thread_root_event_id,
        thread_reply_count,
        thread_reply_is_fallback,
        is_edited,
        poll_data,
        reactions,
        event_type,
        is_redacted,
        redacted_at_ms,
        state_event_type,
        call_type,
        call_declined,
        live_location,
        raw_json,
        delay_id,
        shield,
        send_failure,
        utd,
        read_receipts,
    })
}

fn delay_id_of(raw: &str) -> Option<String> {
    let value = serde_json::from_str::<serde_json::Value>(raw).ok()?;
    value
        .pointer("/unsigned/org.matrix.msc4140.delay_id")
        .or_else(|| value.pointer("/unsigned/delay_id"))
        .and_then(|v| v.as_str())
        .map(ToOwned::to_owned)
}

fn redacted_at_ms_of(raw: &str) -> Option<u64> {
    serde_json::from_str::<serde_json::Value>(raw)
        .ok()?
        .pointer("/unsigned/redacted_because/origin_server_ts")?
        .as_u64()
}

fn map_shield(ev: &EventTimelineItem) -> Option<MessageShield> {
    use matrix_sdk_ui::timeline::TimelineEventShieldState;
    match ev.get_shield(true) {
        TimelineEventShieldState::None => None,
        TimelineEventShieldState::Red { code } => Some(MessageShield {
            level: ShieldLevel::Red,
            code: map_shield_code(code),
        }),
        TimelineEventShieldState::Grey { code } => Some(MessageShield {
            level: ShieldLevel::Grey,
            code: map_shield_code(code),
        }),
    }
}

fn map_shield_code(code: matrix_sdk_ui::timeline::TimelineEventShieldStateCode) -> ShieldCode {
    use matrix_sdk_ui::timeline::TimelineEventShieldStateCode as C;
    match code {
        C::AuthenticityNotGuaranteed => ShieldCode::AuthenticityNotGuaranteed,
        C::UnknownDevice => ShieldCode::UnknownDevice,
        C::UnsignedDevice => ShieldCode::UnsignedDevice,
        C::UnverifiedIdentity => ShieldCode::UnverifiedIdentity,
        C::VerificationViolation => ShieldCode::VerificationViolation,
        C::MismatchedSender => ShieldCode::MismatchedSender,
        C::SentInClear => ShieldCode::SentInClear,
    }
}

fn map_send_failure(ev: &EventTimelineItem) -> SendFailureReason {
    let Some(EventSendState::SendingFailed { error, .. }) = ev.send_state() else {
        return SendFailureReason::Unknown;
    };
    let text = error.to_string();
    let lower = text.to_ascii_lowercase();
    if lower.contains("too large") || lower.contains("m_too_large") {
        SendFailureReason::TooLarge
    } else if lower.contains("unknown device") {
        SendFailureReason::UnknownDevice
    } else if lower.contains("unverified") || lower.contains("not verified") {
        SendFailureReason::UnverifiedDevice
    } else if lower.contains("mismatch") || lower.contains("identity") {
        SendFailureReason::UserIdentityMismatch
    } else {
        SendFailureReason::Unknown
    }
}

fn map_utd(ev: &EventTimelineItem) -> Option<UtdInfo> {
    if !ev.content().is_unable_to_decrypt() {
        return None;
    }
    let raw = ev.latest_json()?;
    let parsed: serde_json::Value = serde_json::from_str(raw.json().get()).ok()?;
    let algorithm = parsed
        .get("content")
        .and_then(|c| c.get("algorithm"))
        .and_then(|a| a.as_str())
        .unwrap_or_default()
        .to_owned();
    Some(UtdInfo {
        algorithm_known: !algorithm.is_empty(),
        is_megolm: algorithm == "m.megolm.v1.aes-sha2",
    })
}

fn extract_sticker(
    content: &matrix_sdk::ruma::events::sticker::StickerEventContent,
) -> StickerInfo {
    use matrix_sdk::ruma::events::{room::MediaSource, sticker::StickerMediaSource};

    fn enc(source: &matrix_sdk::ruma::events::room::EncryptedFile) -> EncFile {
        enc_to_record(source)
    }

    let (mxc_uri, encrypted) = match &content.source {
        StickerMediaSource::Plain(url) => (url.to_string(), None),
        StickerMediaSource::Encrypted(file) => (file.url.to_string(), Some(enc(file))),
        _ => (String::new(), None),
    };

    let (thumbnail_mxc_uri, thumbnail_encrypted) = match &content.info.thumbnail_source {
        Some(MediaSource::Plain(url)) => (Some(url.to_string()), None),
        Some(MediaSource::Encrypted(file)) => (Some(file.url.to_string()), Some(enc(file))),
        None => (None, None),
    };

    StickerInfo {
        mxc_uri,
        mime: content.info.mimetype.clone(),
        size_bytes: content.info.size.map(|v| v.try_into().unwrap_or(0)),
        width: content.info.width.map(|v| v.try_into().unwrap_or(0)),
        height: content.info.height.map(|v| v.try_into().unwrap_or(0)),
        thumbnail_mxc_uri,
        encrypted,
        thumbnail_encrypted,
        is_animated: content.info.is_animated,
        blurhash: content.info.blurhash.clone(),
    }
}

fn extract_attachment(
    msgtype: &matrix_sdk::ruma::events::room::message::MessageType,
) -> Option<AttachmentInfo> {
    use matrix_sdk::ruma::events::room::{MediaSource, message::MessageType as MT};

    // Helper: split a MediaSource into MXC URI and optional EncFile
    fn split_source(source: &MediaSource) -> (String, Option<EncFile>) {
        match source {
            MediaSource::Plain(url) => (url.to_string(), None),
            MediaSource::Encrypted(file) => {
                let url = file.url.to_string();
                let enc = enc_to_record(file.as_ref());
                (url, Some(enc))
            }
        }
    }

    // Helper: same, but for Option<&MediaSource> (used for thumbnails)
    fn split_opt_source(source: Option<&MediaSource>) -> (Option<String>, Option<EncFile>) {
        match source {
            Some(MediaSource::Plain(url)) => (Some(url.to_string()), None),
            Some(MediaSource::Encrypted(file)) => {
                let url = file.url.to_string();
                let enc = enc_to_record(file.as_ref());
                (Some(url), Some(enc))
            }
            None => (None, None),
        }
    }

    match msgtype {
        MT::Image(c) => {
            // main image source
            let (mxc_uri, encrypted) = split_source(&c.source);
            let file_name = c.filename.clone();

            // metadata + thumbnail
            let (w, h, size, mime, thumb_mxc, thumb_enc, blurhash) = c
                .info
                .as_ref()
                .map(|info| {
                    let (thumb_mxc, thumb_enc) = split_opt_source(info.thumbnail_source.as_ref());
                    (
                        info.width.map(|v| u32::try_from(v).unwrap_or(0)),
                        info.height.map(|v| u32::try_from(v).unwrap_or(0)),
                        info.size.map(u64::from),
                        info.mimetype.clone(),
                        thumb_mxc,
                        thumb_enc,
                        info.blurhash.clone(),
                    )
                })
                .unwrap_or((None, None, None, None, None, None, None));

            Some(AttachmentInfo {
                kind: AttachmentKind::Image,
                mxc_uri,
                file_name,
                mime,
                size_bytes: size,
                width: w,
                height: h,
                duration_ms: None,
                thumbnail_mxc_uri: thumb_mxc,
                encrypted,
                thumbnail_encrypted: thumb_enc,
                waveform: None,
                is_voice: None,
                blurhash,
            })
        }

        MT::Video(c) => {
            let (mxc_uri, encrypted) = split_source(&c.source);
            let file_name = c.filename.clone();

            let (w, h, size, mime, dur, thumb_mxc, thumb_enc, blurhash) = c
                .info
                .as_ref()
                .map(|info| {
                    let (thumb_mxc, thumb_enc) = split_opt_source(info.thumbnail_source.as_ref());
                    (
                        info.width.map(|v| u32::try_from(v).unwrap_or(0)),
                        info.height.map(|v| u32::try_from(v).unwrap_or(0)),
                        info.size.map(u64::from),
                        info.mimetype.clone(),
                        info.duration.map(|d| d.as_millis() as u64),
                        thumb_mxc,
                        thumb_enc,
                        info.blurhash.clone(),
                    )
                })
                .unwrap_or((None, None, None, None, None, None, None, None));
            let (thumb_mxc, thumb_enc) = if thumb_mxc.is_some() {
                (thumb_mxc, thumb_enc)
            } else {
                (Some(mxc_uri.clone()), encrypted.clone())
            };

            Some(AttachmentInfo {
                kind: AttachmentKind::Video,
                mxc_uri: mxc_uri.clone(),
                file_name,
                mime,
                size_bytes: size,
                width: w,
                height: h,
                duration_ms: dur,
                thumbnail_mxc_uri: thumb_mxc.or_else(|| Some(mxc_uri.clone())),
                encrypted,
                thumbnail_encrypted: thumb_enc,
                waveform: None,
                is_voice: None,
                blurhash,
            })
        }

        MT::File(c) => {
            let (mxc_uri, encrypted) = split_source(&c.source);
            let file_name = c.filename.clone();

            let (size, mime, thumb_mxc, thumb_enc) = c
                .info
                .as_ref()
                .map(|info| {
                    let (thumb_mxc, thumb_enc) = split_opt_source(info.thumbnail_source.as_ref());
                    (
                        info.size.map(u64::from),
                        info.mimetype.clone(),
                        thumb_mxc,
                        thumb_enc,
                    )
                })
                .unwrap_or((None, None, None, None));

            Some(AttachmentInfo {
                kind: AttachmentKind::File,
                mxc_uri,
                file_name,
                mime,
                size_bytes: size,
                width: None,
                height: None,
                duration_ms: None,
                thumbnail_mxc_uri: thumb_mxc,
                encrypted,
                thumbnail_encrypted: thumb_enc,
                waveform: None,
                is_voice: None,
                blurhash: None,
            })
        }

        MT::Audio(c) => {
            let (mxc_uri, encrypted) = split_source(&c.source);
            let file_name = c.filename.clone();

            let (size, mime, dur) = c
                .info
                .as_ref()
                .map(|info| {
                    (
                        info.size.map(u64::from),
                        info.mimetype.clone(),
                        info.duration.map(|d| d.as_millis() as u64),
                    )
                })
                .unwrap_or((None, None, None));

            let (waveform, is_voice) = match c.audio.as_ref() {
                Some(details) => (
                    {
                        let w: Vec<f32> = details
                            .waveform
                            .iter()
                            .map(|a| u32::try_from(a.get()).unwrap_or(0).min(1024) as f32 / 1024.0)
                            .collect();
                        if w.is_empty() { None } else { Some(w) }
                    },
                    Some(c.voice.is_some()),
                ),
                None => (None, if c.voice.is_some() { Some(true) } else { None }),
            };
            let dur = dur.or_else(|| {
                c.audio
                    .as_ref()
                    .map(|details| details.duration.as_millis() as u64)
            });

            Some(AttachmentInfo {
                kind: AttachmentKind::Audio,
                mxc_uri,
                file_name,
                mime,
                size_bytes: size,
                width: None,
                height: None,
                duration_ms: dur,
                thumbnail_mxc_uri: None,
                encrypted,
                thumbnail_encrypted: None,
                waveform,
                is_voice,
                blurhash: None,
            })
        }

        _ => None,
    }
}

fn enc_to_record(ef: &EncryptedFile) -> EncFile {
    EncFile {
        url: ef.url.to_string(),
        json: serde_json::to_string(ef).unwrap_or_default(),
    }
}

fn mentions_me_from_raw(
    raw: &matrix_sdk::ruma::serde::Raw<matrix_sdk::ruma::events::AnySyncTimelineEvent>,
    me: &str,
) -> bool {
    if me.is_empty() {
        return false;
    }
    let Ok(value) = raw.deserialize_as::<serde_json::Value>() else {
        return false;
    };
    let mentions = &value["content"]["m.mentions"];
    if mentions["room"].as_bool() == Some(true) {
        return true;
    }
    mentions["user_ids"]
        .as_array()
        .is_some_and(|ids| ids.iter().any(|id| id.as_str() == Some(me)))
}

async fn map_event_id_via_timeline(
    mgr: &TimelineManager,
    client: &SdkClient,
    rid: &ruma::OwnedRoomId,
    eid: &ruma::OwnedEventId,
) -> Option<(MessageEvent, bool)> {
    let tl = mgr.timeline_for(rid).await?;
    let _ = tl.fetch_details_for_event(eid.as_ref()).await;

    let items = tl.items().await;
    let item = items.iter().find(|item| {
        item.as_event()
            .and_then(|event| event.event_id())
            .is_some_and(|id| id.as_str() == eid.as_str())
    })?;
    let event = item.as_event()?;
    let item_id = item.unique_id().0.to_string();
    let me = client.user_id().map(|u| u.to_string()).unwrap_or_default();
    let mentions_me = event
        .original_json()
        .is_some_and(|raw| mentions_me_from_raw(raw, &me));
    map_timeline_event(event, rid.as_str(), Some(&item_id), &me).map(|message| (message, mentions_me))
}

fn search_hit_from_event(
    ev: &matrix_sdk_base::deserialized_responses::TimelineEvent,
    room_id: &str,
    me: &str,
) -> Option<SearchHit> {
    let event: AnySyncTimelineEvent = ev.raw().deserialize().ok()?;
    let body = match event {
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::RoomMessage(message)) => {
            let content = &message.as_original()?.content;
            let body = room_message_search_body(&content.msgtype)?;
            Some(reply_body(&body, is_reply_content(content)))
        }
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::Sticker(sticker)) => {
            let body = sticker.as_original()?.content.body.trim().to_owned();
            (!body.is_empty()).then_some(body)
        }
        _ => None,
    }?;
    let timestamp_ms: u64 = ev.timestamp().map(|ts| ts.0.into()).unwrap_or(0);
    Some(SearchHit {
        room_id: room_id.to_owned(),
        event_id: ev.event_id().map(|id| id.to_string()).unwrap_or_default(),
        sender: ev.sender().map(|user| user.to_string()).unwrap_or_default(),
        body,
        timestamp_ms,
        thread_root_event_id: matrix_sdk_base::serde_helpers::extract_thread_root(ev.raw())
            .map(|id| id.to_string()),
        mentions_me: mentions_me_from_raw(ev.raw(), me),
    })
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum MediaKind {
    Image,
    Video,
    Audio,
    File,
    Other,
}

impl MediaKind {
    pub(crate) fn as_str(self) -> &'static str {
        match self {
            MediaKind::Image => "image",
            MediaKind::Video => "video",
            MediaKind::Audio => "audio",
            MediaKind::File => "file",
            MediaKind::Other => "other",
        }
    }

    pub(crate) fn from_str(value: &str) -> Option<Self> {
        match value {
            "image" => Some(MediaKind::Image),
            "video" => Some(MediaKind::Video),
            "audio" => Some(MediaKind::Audio),
            "file" => Some(MediaKind::File),
            "other" => Some(MediaKind::Other),
            _ => None,
        }
    }
}

pub(crate) struct RoomMedia {
    pub(crate) messages: u64,
    pub(crate) files: u64,
    pub(crate) uris: Vec<(String, MediaKind)>,
}

pub(crate) struct MediaItemSource {
    uri: String,
    thumbnail_uri: Option<String>,
    kind: MediaKind,
    body: String,
    room_id: OwnedRoomId,
}

pub(crate) async fn collect_room_media(
    store: &DynEventCacheStore,
    room_id: &RoomId,
) -> Result<RoomMedia, FfiError> {
    let mut media = RoomMedia { messages: 0, files: 0, uris: Vec::new() };

    for (event_type, is_message) in [("m.room.message", true), ("m.sticker", false)] {
        let events = store.get_room_events(room_id, Some(event_type), None).await.ffi()?;
        for event in &events {
            if is_message {
                media.messages += 1;
            }
            if let Some((kind, uris)) = media_of(event) {
                media.files += 1;
                media.uris.extend(uris.into_iter().map(|uri| (uri, kind)));
            }
        }
    }

    Ok(media)
}

pub(crate) async fn collect_media_items(
    sdk: &SdkClient,
    room_id: Option<&RoomId>,
    kind_filter: Option<MediaKind>,
) -> Result<Vec<MediaItem>, FfiError> {
    let room_ids: Vec<OwnedRoomId> = match room_id {
        Some(room_id) => vec![room_id.to_owned()],
        None => sdk
            .rooms()
            .into_iter()
            .map(|room| room.room_id().to_owned())
            .collect(),
    };

    let mut sources = Vec::new();
    {
        let Ok(state) = sdk.event_cache_store().lock().await else {
            return Ok(Vec::new());
        };
        let store = match state {
            EventCacheStoreLockState::Clean(store)
            | EventCacheStoreLockState::Dirty(store) => store,
        };

        for room_id in &room_ids {
            for event_type in ["m.room.message", "m.sticker"] {
                let events = store
                    .get_room_events(room_id, Some(event_type), None)
                    .await
                    .ffi()?;
                for event in &events {
                    let Some(item) = media_item_of(event, room_id) else {
                        continue;
                    };
                    if kind_filter.map_or(true, |kind| kind == item.kind) {
                        sources.push(item);
                    }
                }
            }
        }
    }

    let mut seen = std::collections::HashSet::new();
    sources.retain(|item| seen.insert(item.uri.clone()));

    let uris = media_store_uris(sources.iter().flat_map(|item| {
        std::iter::once(item.uri.as_str()).chain(item.thumbnail_uri.as_deref())
    }));
    let sizes: HashMap<String, u64> = media_sizes_of(sdk, &uris)
        .await
        .into_iter()
        .map(|(uri, size)| (uri.to_string(), size))
        .collect();

    let mut items: Vec<MediaItem> = sources
        .into_iter()
        .map(|item| {
            let main = sizes.get(&item.uri).copied().unwrap_or(0);
            let thumbnail = item
                .thumbnail_uri
                .as_deref()
                .filter(|thumbnail| *thumbnail != item.uri.as_str())
                .and_then(|thumbnail| sizes.get(thumbnail).copied())
                .unwrap_or(0);
            MediaItem {
                uri: item.uri,
                thumbnail_uri: item.thumbnail_uri,
                kind: item.kind.as_str().to_owned(),
                size: main + thumbnail,
                body: item.body,
                room_id: item.room_id.to_string(),
            }
        })
        .filter(|item| item.size > 0)
        .collect();

    items.sort_by(|a, b| b.size.cmp(&a.size).then_with(|| a.body.cmp(&b.body)));
    Ok(items)
}

pub(crate) async fn clear_media_uris(sdk: &SdkClient, uris: &[String]) -> Result<(), FfiError> {
    let uris = media_store_uris(uris.iter().map(String::as_str));
    let media = sdk.media();
    for uri in &uris {
        media.remove_media_content_for_uri(uri).await.ffi()?;
    }
    Ok(())
}

fn media_item_uris(item: &MediaItem) -> Vec<String> {
    let mut uris = vec![item.uri.clone()];
    if let Some(thumbnail_uri) = &item.thumbnail_uri {
        if thumbnail_uri != &item.uri {
            uris.push(thumbnail_uri.clone());
        }
    }
    uris
}

pub(crate) async fn clear_media_type_for(
    sdk: &SdkClient,
    kind: MediaKind,
) -> Result<(), FfiError> {
    let items = collect_media_items(sdk, None, Some(kind)).await?;
    let uris: Vec<String> = items.iter().flat_map(media_item_uris).collect();
    clear_media_uris(sdk, &uris).await
}

pub(crate) async fn clear_media_above_size_for(
    sdk: &SdkClient,
    min_size: u64,
) -> Result<(), FfiError> {
    let items = collect_media_items(sdk, None, None).await?;
    let uris: Vec<String> = items
        .iter()
        .filter(|item| item.size > min_size)
        .flat_map(media_item_uris)
        .collect();
    clear_media_uris(sdk, &uris).await
}

pub(crate) fn media_store_uris<'a>(uris: impl IntoIterator<Item = &'a str>) -> Vec<OwnedMxcUri> {
    let mut uris: Vec<&str> = uris.into_iter().collect();
    uris.sort_unstable();
    uris.dedup();
    uris.into_iter().filter_map(|uri| OwnedMxcUri::try_from(uri).ok()).collect()
}

pub(crate) async fn media_sizes_of(
    sdk: &SdkClient,
    uris: &[OwnedMxcUri],
) -> Vec<(OwnedMxcUri, u64)> {
    if uris.is_empty() {
        return Vec::new();
    }

    match sdk.media_store().lock().await {
        Ok(store) => store.media_sizes(uris).await.unwrap_or_default().into_iter().collect(),
        Err(_) => Vec::new(),
    }
}

fn media_of(
    ev: &matrix_sdk_base::deserialized_responses::TimelineEvent,
) -> Option<(MediaKind, Vec<String>)> {
    use matrix_sdk::ruma::events::{room::MediaSource, sticker::StickerMediaSource};

    let event: AnySyncTimelineEvent = ev.raw().deserialize().ok()?;
    match event {
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::RoomMessage(message)) => {
            let msgtype = &message.as_original()?.content.msgtype;
            let kind = match msgtype {
                matrix_sdk::ruma::events::room::message::MessageType::Image(_) => MediaKind::Image,
                matrix_sdk::ruma::events::room::message::MessageType::Video(_) => MediaKind::Video,
                matrix_sdk::ruma::events::room::message::MessageType::Audio(_) => MediaKind::Audio,
                matrix_sdk::ruma::events::room::message::MessageType::File(_) => MediaKind::File,
                _ => MediaKind::Other,
            };
            let attachment = extract_attachment(msgtype)?;
            let mut uris = vec![attachment.mxc_uri];
            uris.extend(attachment.thumbnail_mxc_uri);
            Some((kind, uris))
        }
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::Sticker(sticker)) => {
            let content = &sticker.as_original()?.content;
            let mut uris = vec![match &content.source {
                StickerMediaSource::Plain(url) => url.to_string(),
                StickerMediaSource::Encrypted(file) => file.url.to_string(),
                _ => return None,
            }];
            uris.extend(content.info.thumbnail_source.as_ref().map(|source| match source {
                MediaSource::Plain(url) => url.to_string(),
                MediaSource::Encrypted(file) => file.url.to_string(),
            }));
            Some((MediaKind::Other, uris))
        }
        _ => None,
    }
}

fn media_item_of(
    ev: &matrix_sdk_base::deserialized_responses::TimelineEvent,
    room_id: &RoomId,
) -> Option<MediaItemSource> {
    use matrix_sdk::media::MediaEventContent;
    use matrix_sdk::ruma::events::room::message::MessageType;

    fn source_uri(source: MediaSource) -> String {
        match source {
            MediaSource::Plain(uri) => uri.to_string(),
            MediaSource::Encrypted(file) => file.url.to_string(),
        }
    }

    fn media_sources(content: &dyn MediaEventContent) -> Option<(String, Option<String>)> {
        let source = content.source();
        let thumbnail = content.thumbnail_source();
        match (source, thumbnail) {
            (Some(source), thumbnail) => {
                let uri = source_uri(source);
                let thumbnail_uri = thumbnail
                    .map(source_uri)
                    .filter(|thumbnail| *thumbnail != uri.as_str());
                Some((uri, thumbnail_uri))
            }
            (None, Some(thumbnail)) => Some((source_uri(thumbnail), None)),
            (None, None) => None,
        }
    }

    let event: AnySyncTimelineEvent = ev.raw().deserialize().ok()?;
    let (kind, body, (uri, thumbnail_uri)) = match event {
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::RoomMessage(message)) => {
            let content = &message.as_original()?.content;
            let (kind, body, content): (MediaKind, String, &dyn MediaEventContent) =
                match &content.msgtype {
                    MessageType::Image(content) => (
                        MediaKind::Image,
                        content
                            .filename
                            .clone()
                            .unwrap_or_else(|| content.body.clone()),
                        content,
                    ),
                    MessageType::Video(content) => (
                        MediaKind::Video,
                        content
                            .filename
                            .clone()
                            .unwrap_or_else(|| content.body.clone()),
                        content,
                    ),
                    MessageType::Audio(content) => (
                        MediaKind::Audio,
                        content
                            .filename
                            .clone()
                            .unwrap_or_else(|| content.body.clone()),
                        content,
                    ),
                    MessageType::File(content) => (
                        MediaKind::File,
                        content
                            .filename
                            .clone()
                            .unwrap_or_else(|| content.body.clone()),
                        content,
                    ),
                    MessageType::Location(content) => {
                        (MediaKind::Other, content.body.clone(), content)
                    }
                    _ => return None,
                };
            (kind, body, media_sources(content)?)
        }
        AnySyncTimelineEvent::MessageLike(AnySyncMessageLikeEvent::Sticker(sticker)) => {
            let content = &sticker.as_original()?.content;
            (MediaKind::Image, content.body.clone(), media_sources(content)?)
        }
        _ => return None,
    };

    Some(MediaItemSource {
        uri,
        thumbnail_uri,
        kind,
        body,
        room_id: room_id.to_owned(),
    })
}

fn room_message_search_body(
    msgtype: &matrix_sdk::ruma::events::room::message::MessageType,
) -> Option<String> {
    use matrix_sdk::ruma::events::room::message::MessageType;

    let body = match msgtype {
        MessageType::Text(content) => content.body.clone(),
        MessageType::Emote(content) => content.body.clone(),
        MessageType::Notice(content) => content.body.clone(),
        MessageType::ServerNotice(content) => content.body.clone(),
        MessageType::Location(content) => content.body.clone(),
        MessageType::Image(content) => media_search_label(content.filename(), content.caption()),
        MessageType::Video(content) => media_search_label(content.filename(), content.caption()),
        MessageType::Audio(content) => media_search_label(content.filename(), content.caption()),
        MessageType::File(content) => media_search_label(content.filename(), content.caption()),
        _ => return None,
    };
    let trimmed = body.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.to_owned())
    }
}

fn media_search_label(filename: &str, caption: Option<&str>) -> String {
    match caption.map(str::trim) {
        Some(caption) if !caption.is_empty() => format!("{filename} {caption}"),
        _ => filename.to_owned(),
    }
}

fn render_timeline_text(ev: &EventTimelineItem, me: &str) -> String {
    #[allow(unreachable_patterns)]
    match ev.content() {
        TimelineItemContent::MsgLike(msg_like) => render_msg_like(ev, msg_like),
        TimelineItemContent::MembershipChange(change) => render_membership_change(ev, change, me),
        TimelineItemContent::ProfileChange(change) => render_profile_change(ev, change, me),
        TimelineItemContent::OtherState(state) => render_other_state(ev, state, me),

        TimelineItemContent::FailedToParseMessageLike { event_type, .. } => {
            format!("Unsupported message-like event: {}", event_type)
        }
        TimelineItemContent::FailedToParseState { event_type, .. } => {
            format!("Unsupported state event: {}", event_type)
        }

        // don't show call signalling messages
        TimelineItemContent::CallInvite => String::new(),
        TimelineItemContent::RtcNotification { .. } => String::new(),

        _ => String::new(),
    }
}

fn render_msg_like(_ev: &EventTimelineItem, ml: &MsgLikeContent) -> String {
    use MsgLikeKind::*;
    match &ml.kind {
        Message(m) => render_message_text(m, ml.in_reply_to.is_some()),
        Sticker(_s) => "sent a sticker".to_string(),
        Poll(_p) => "started a poll".to_string(),
        Redacted => "Message deleted".to_string(),
        UnableToDecrypt(_e) => "Unable to decrypt this message".to_string(),
        Other(_) => "Custom message".to_string(),
        LiveLocation(_) => "shared live location".to_string(),
    }
}

fn render_message_text(msg: &matrix_sdk_ui::timeline::Message, is_reply: bool) -> String {
    let s = reply_body(msg.body(), is_reply);
    if s.trim().is_empty() {
        "Encrypted or unsupported message. Verify this session or restore keys to view.".to_owned()
    } else {
        s
    }
}

fn is_verification_request(msgtype: &matrix_sdk::ruma::events::room::message::MessageType) -> bool {
    matches!(
        msgtype,
        matrix_sdk::ruma::events::room::message::MessageType::VerificationRequest(_)
    )
}

fn is_call_noise(event: &AnySyncTimelineEvent) -> bool {
    let ty = event.event_type().to_string();

    (ty.starts_with("m.rtc.") && !ty.contains("notify"))
        || (ty.starts_with("org.matrix.msc3401.call.") && !ty.contains("notify"))
        || (ty.starts_with("m.call.") && !ty.contains("notify") && !ty.contains("hangup"))
}

pub(crate) fn timeline_event_filter(
    event: &AnySyncTimelineEvent,
    rules: &RoomVersionRules,
) -> bool {
    default_event_filter(event, rules) && !is_call_noise(event)
}

pub(crate) async fn latest_room_event_for(
    room: &Room,
    mgr: &TimelineManager,
) -> Option<LatestRoomEvent> {
    use matrix_sdk_ui::timeline::{LatestEventValue, RoomExt as _};

    let latest = room.latest_event().await;
    let me = room.own_user_id().to_string();

    match latest {
        LatestEventValue::None => {
            let rid = room.room_id().to_owned();
            latest_room_event_from_timeline_scan(mgr, &rid).await
        }
        LatestEventValue::Remote {
            timestamp,
            sender,
            is_own: _,
            profile,
            content,
        } => map_latest_event_from_content(content, timestamp, sender, &profile, &me),
        LatestEventValue::RemoteInvite {
            timestamp,
            inviter,
            inviter_profile,
        } => Some(LatestRoomEvent {
            event_id: "".to_owned(),
            sender_display_name: inviter
                .as_ref()
                .and_then(|u| map_sender_profile(u, &inviter_profile).0),
            sender: inviter.map(|u| u.to_string()).unwrap_or_default(),
            body: Some("Invited you to join".to_owned()),
            msgtype: None,
            event_type: "m.room.member".to_owned(),
            timestamp: i64::from(timestamp.get()),
            is_redacted: false,
            is_encrypted: false,
            sticker: None,
            attachment: None,
        }),
        LatestEventValue::Local {
            timestamp,
            sender,
            profile,
            content,
            state: _,
        } => map_latest_event_from_content(content, timestamp, sender, &profile, &me),
    }
}

fn map_latest_event_from_content(
    content: matrix_sdk_ui::timeline::TimelineItemContent,
    timestamp: ruma::MilliSecondsSinceUnixEpoch,
    sender: ruma::OwnedUserId,
    profile: &matrix_sdk_ui::timeline::TimelineDetails<matrix_sdk_ui::timeline::Profile>,
    me: &str,
) -> Option<LatestRoomEvent> {
    let actor_name = profile_display_name(&sender, profile);
    let actor_is_me = !me.is_empty() && sender.as_str() == me;
    let sender_display_name = map_sender_profile(&sender, profile).0;
    use matrix_sdk_ui::timeline::TimelineItemContent;

    let event_type: String;
    let msgtype: Option<String>;
    let body: Option<String>;
    let is_redacted: bool;
    let is_encrypted: bool;
    let mut sticker: Option<StickerInfo> = None;
    let mut attachment: Option<AttachmentInfo> = None;

    match content {
        TimelineItemContent::MsgLike(ml) => {
            use matrix_sdk_ui::timeline::MsgLikeKind;
            match &ml.kind {
                MsgLikeKind::Message(m) => {
                    if is_verification_request(m.msgtype()) {
                        return None;
                    }
                    let text = render_message_text(m, ml.in_reply_to.is_some());
                    if text.trim().is_empty() {
                        return None;
                    }
                    body = Some(text);
                    event_type = "m.room.message".to_owned();
                    attachment = extract_attachment(m.msgtype());
                    msgtype = Some(match m.msgtype() {
                        matrix_sdk::ruma::events::room::message::MessageType::Image(_) => {
                            "m.image".to_owned()
                        }
                        matrix_sdk::ruma::events::room::message::MessageType::Video(_) => {
                            "m.video".to_owned()
                        }
                        matrix_sdk::ruma::events::room::message::MessageType::Audio(_) => {
                            "m.audio".to_owned()
                        }
                        matrix_sdk::ruma::events::room::message::MessageType::File(_) => {
                            "m.file".to_owned()
                        }
                        matrix_sdk::ruma::events::room::message::MessageType::Text(_) => {
                            "m.text".to_owned()
                        }
                        matrix_sdk::ruma::events::room::message::MessageType::Notice(_) => {
                            "m.notice".to_owned()
                        }
                        matrix_sdk::ruma::events::room::message::MessageType::Emote(_) => {
                            "m.emote".to_owned()
                        }
                        matrix_sdk::ruma::events::room::message::MessageType::Location(_) => {
                            "m.location".to_owned()
                        }
                        other => {
                            trace!(
                                "Unknown m.room.message msgtype (map_latest_event): {}",
                                other.msgtype()
                            );
                            "m.text".to_owned()
                        }
                    });
                    is_redacted = false;
                    is_encrypted = false;
                }
                MsgLikeKind::Sticker(sticker_event) => {
                    sticker = Some(extract_sticker_info(sticker_event));
                    msgtype = Some("m.sticker".to_owned());
                    body = None;
                    event_type = "m.sticker".to_owned();
                    is_redacted = false;
                    is_encrypted = false;
                }
                MsgLikeKind::Poll(_) => {
                    msgtype = None;
                    body = Some("Started a poll".to_owned());
                    event_type = "m.poll.start".to_owned();
                    is_redacted = false;
                    is_encrypted = false;
                }
                MsgLikeKind::Redacted => {
                    msgtype = None;
                    body = None;
                    event_type = "m.room.message".to_owned();
                    is_redacted = true;
                    is_encrypted = false;
                }
                MsgLikeKind::UnableToDecrypt(_) => {
                    msgtype = None;
                    body = None;
                    event_type = "m.room.encrypted".to_owned();
                    is_redacted = false;
                    is_encrypted = true;
                }
                MsgLikeKind::Other(_) => {
                    msgtype = None;
                    body = Some("Custom event".to_owned());
                    event_type = "m.room.message".to_owned();
                    is_redacted = false;
                    is_encrypted = false;
                }
                MsgLikeKind::LiveLocation(_) => {
                    msgtype = Some("m.location".to_owned());
                    body = Some("shared live location".to_owned());
                    event_type = "m.location".to_owned();
                    is_redacted = false;
                    is_encrypted = false;
                }
            }
        }
        TimelineItemContent::CallInvite => {
            msgtype = None;
            body = None;
            event_type = "m.call.invite".to_owned();
            is_redacted = false;
            is_encrypted = false;
        }
        TimelineItemContent::RtcNotification { call_intent, .. } => {
            msgtype = None;
            body = match call_intent {
                Some(CallIntent::Video) => Some("Video Call started".to_string()),
                Some(CallIntent::Audio) => Some("Audio Call started".to_string()),
                Some(_) | None => Some("Call started".to_string()),
            };
            event_type = "m.rtc.notification".to_owned();
            is_redacted = false;
            is_encrypted = false;
        }
        TimelineItemContent::MembershipChange(ch) => {
            use matrix_sdk_ui::timeline::MembershipChange as MC;
            let subject = display_name_or_localpart(ch.user_id(), ch.display_name());
            body = Some(match ch.change() {
                Some(MC::Joined) => format!("{subject} joined the room"),
                Some(MC::Left) => format!("{subject} left the room"),
                Some(MC::Invited) => format!("{subject} was invited"),
                Some(MC::Kicked) => format!("{subject} was removed"),
                Some(MC::Banned) => format!("{subject} was banned"),
                Some(MC::Unbanned) => format!("{subject} was unbanned"),
                Some(MC::InvitationAccepted) => format!("{subject} joined"),
                Some(MC::InvitationRejected) => format!("{subject} rejected invite"),
                Some(MC::InvitationRevoked) => format!("{subject} invite revoked"),
                Some(MC::KickedAndBanned) => format!("{subject} was removed and banned"),
                Some(MC::Knocked) => format!("{subject} knocked"),
                Some(MC::KnockAccepted) => format!("{subject} knock accepted"),
                Some(MC::KnockDenied) => format!("{subject} knock denied"),
                Some(MC::KnockRetracted) => format!("{subject} knock retracted"),
                _ => format!("{subject} membership changed"),
            });
            msgtype = None;
            event_type = "m.room.member".to_owned();
            is_redacted = false;
            is_encrypted = false;
        }
        TimelineItemContent::ProfileChange(_) => {
            return None;
        }
        TimelineItemContent::OtherState(state) => {
            let text = render_other_state_text(&actor_name, actor_is_me, state.content());
            if text.is_empty() {
                return None;
            }
            body = Some(text);
            msgtype = None;
            event_type = state.content().event_type().to_string();
            is_redacted = false;
            is_encrypted = false;
        }
        TimelineItemContent::FailedToParseMessageLike { .. } => {
            return None;
        }
        TimelineItemContent::FailedToParseState { .. } => {
            return None;
        }
    };

    if is_room_list_preview_noise(&event_type) {
        return None;
    }

    Some(LatestRoomEvent {
        event_id: "".to_owned(),
        sender: sender.to_string(),
        sender_display_name,
        body,
        msgtype,
        event_type,
        timestamp: i64::from(timestamp.get()),
        is_redacted,
        is_encrypted,
        sticker,
        attachment,
    })
}

fn is_room_list_preview_noise(event_type: &str) -> bool {
    event_type == "org.matrix.msc3401.call.member"
        || event_type == "m.call.member"
        || event_type == "m.rtc.member"
}

async fn latest_room_event_from_timeline_scan(
    mgr: &TimelineManager,
    room_id: &matrix_sdk::ruma::OwnedRoomId,
) -> Option<LatestRoomEvent> {
    let tl = mgr.timeline_for(room_id).await?;

    let items = tl.items().await;
    for ev in items.iter().rev().filter_map(|it| it.as_event()) {
        if let Some(mapped) = try_map_timeline_event(ev) {
            if !is_room_list_preview_noise(&mapped.event_type) {
                return Some(mapped);
            }
        }
    }
    None
}

fn try_map_timeline_event(
    ev: &matrix_sdk_ui::timeline::EventTimelineItem,
) -> Option<LatestRoomEvent> {
    use matrix_sdk::ruma::events::room::message::MessageType;

    let ts: u64 = ev.timestamp().0.into();
    let event_id = ev.event_id().map(|e| e.to_string()).unwrap_or_default();
    let sender = ev.sender().to_string();
    let sender_display_name = map_sender_profile(ev.sender(), ev.sender_profile()).0;

    let mut msgtype: Option<String> = None;
    let mut event_type = "m.room.message".to_owned();
    let mut is_redacted = false;
    let mut is_encrypted = false;
    let mut sticker: Option<StickerInfo> = None;
    let mut attachment: Option<AttachmentInfo> = None;
    let body: Option<String>;

    match ev.content() {
        TimelineItemContent::MsgLike(ml) => match &ml.kind {
            MsgLikeKind::Message(m) => {
                if is_verification_request(m.msgtype()) {
                    return None;
                }
                let text = render_message_text(m, ml.in_reply_to.is_some());
                if text.trim().is_empty() {
                    return None;
                }
                body = Some(text);

                attachment = extract_attachment(m.msgtype());
                match m.msgtype() {
                    MessageType::Image(_) => msgtype = Some("m.image".to_owned()),
                    MessageType::Video(_) => msgtype = Some("m.video".to_owned()),
                    MessageType::Audio(_) => msgtype = Some("m.audio".to_owned()),
                    MessageType::File(_) => msgtype = Some("m.file".to_owned()),
                    MessageType::Text(_) => msgtype = Some("m.text".to_owned()),
                    MessageType::Notice(_) => msgtype = Some("m.notice".to_owned()),
                    MessageType::Emote(_) => msgtype = Some("m.emote".to_owned()),
                    MessageType::Location(_) => msgtype = Some("m.location".to_owned()),
                    other => {
                        trace!(
                            "Unknown m.room.message msgtype: {}",
                            other.msgtype()
                        );
                    }
                }
            }
            MsgLikeKind::Sticker(sticker_event) => {
                sticker = Some(extract_sticker_info(sticker_event));
                msgtype = Some("m.sticker".to_owned());
                body = None;
            }
            MsgLikeKind::Poll(_) => {
                event_type = "m.poll.start".to_owned();
                body = None;
            }
            MsgLikeKind::Redacted => {
                is_redacted = true;
                body = None;
            }
            MsgLikeKind::UnableToDecrypt(_) => {
                is_encrypted = true;
                body = None;
            }
            MsgLikeKind::Other(_) => {
                body = Some("Custom event".to_owned());
            }
            MsgLikeKind::LiveLocation(_) => {
                msgtype = Some("m.location".to_owned());
                body = Some("shared live location".to_owned());
            }
        },
        TimelineItemContent::CallInvite => {
            event_type = "m.call.invite".to_owned();
            body = None;
        }
        TimelineItemContent::RtcNotification { call_intent, .. } => {
            event_type = "m.rtc.notification".to_owned();
            body = match call_intent {
                Some(CallIntent::Video) => Some("Video Call started".to_string()),
                Some(CallIntent::Audio) => Some("Audio Call started".to_string()),
                Some(_) | None => Some("Call started".to_string()),
            };
        }
        TimelineItemContent::MembershipChange(ch) => {
            use matrix_sdk_ui::timeline::MembershipChange as MC;
            let subject = display_name_or_localpart(ch.user_id(), ch.display_name());
            body = Some(match ch.change() {
                Some(MC::Joined) => format!("{subject} joined the room"),
                Some(MC::Left) => format!("{subject} left the room"),
                Some(MC::Invited) => format!("{subject} was invited"),
                Some(MC::Kicked) => format!("{subject} was removed"),
                Some(MC::Banned) => format!("{subject} was banned"),
                Some(MC::Unbanned) => format!("{subject} was unbanned"),
                Some(MC::InvitationAccepted) => format!("{subject} joined"),
                Some(MC::InvitationRejected) => format!("{subject} rejected invite"),
                Some(MC::InvitationRevoked) => format!("{subject} invite revoked"),
                Some(MC::KickedAndBanned) => format!("{subject} was removed and banned"),
                Some(MC::Knocked) => format!("{subject} knocked"),
                Some(MC::KnockAccepted) => format!("{subject} knock accepted"),
                Some(MC::KnockDenied) => format!("{subject} knock denied"),
                Some(MC::KnockRetracted) => format!("{subject} knock retracted"),
                _ => format!("{subject} membership changed"),
            });
            msgtype = None;
            event_type = "m.room.member".to_owned();
            is_redacted = false;
            is_encrypted = false;
        }
        TimelineItemContent::ProfileChange(_) => {
            return None;
        }
        TimelineItemContent::OtherState(state) => {
            let text = render_other_state_text(&profile_display_name(ev.sender(), ev.sender_profile()), false, state.content());
            if text.is_empty() {
                return None;
            }
            body = Some(text);
            msgtype = None;
            event_type = state.content().event_type().to_string();
            is_redacted = false;
            is_encrypted = false;
        }
        TimelineItemContent::FailedToParseMessageLike { .. } => {
            return None;
        }
        TimelineItemContent::FailedToParseState { .. } => {
            return None;
        }
    }

    Some(LatestRoomEvent {
        event_id,
        sender,
        sender_display_name,
        body,
        msgtype,
        event_type,
        timestamp: ts as i64,
        is_redacted,
        is_encrypted,
        sticker,
        attachment,
    })
}

fn strip_reply_fallback_html(html: &str) -> String {
    let mut current = html.to_owned();
    loop {
        let next = strip_reply_fallback_html_once(&current);
        if next == current {
            return current;
        }
        current = next;
    }
}

fn strip_reply_fallback_html_once(html: &str) -> String {
    const REPLY_OPEN: &str = "<mx-reply>";
    const REPLY_CLOSE: &str = "</mx-reply>";
    const QUOTE_OPEN: &str = "<blockquote>";
    const QUOTE_CLOSE: &str = "</blockquote>";

    let trimmed = html.trim_start();

    if let Some(rest) = trimmed.strip_prefix(REPLY_OPEN) {
        let Some(end) = rest.find(REPLY_CLOSE) else {
            return html.to_owned();
        };
        return rest[end + REPLY_CLOSE.len()..].trim_start().to_owned();
    }

    let Some(rest) = trimmed.strip_prefix(QUOTE_OPEN) else {
        return html.to_owned();
    };
    let Some(end) = blockquote_end(rest) else {
        return html.to_owned();
    };
    if !rest[..end].contains("In reply to") {
        return html.to_owned();
    }
    rest[end + QUOTE_CLOSE.len()..].trim_start().to_owned()
}

fn blockquote_end(rest: &str) -> Option<usize> {
    const OPEN: &str = "<blockquote>";
    const CLOSE: &str = "</blockquote>";

    let mut depth = 1usize;
    let mut offset = 0usize;
    loop {
        let open = rest[offset..].find(OPEN).map(|index| offset + index);
        let close = rest[offset..].find(CLOSE).map(|index| offset + index);
        let (index, opening) = match (open, close) {
            (Some(open), Some(close)) if open < close => (open, true),
            (Some(_), Some(close)) => (close, false),
            (Some(open), None) => (open, true),
            (None, Some(close)) => (close, false),
            (None, None) => return None,
        };
        if opening {
            depth += 1;
            offset = index + OPEN.len();
        } else {
            depth -= 1;
            if depth == 0 {
                return Some(index);
            }
            offset = index + CLOSE.len();
        }
    }
}

fn reply_body(body: &str, is_reply: bool) -> String {
    if is_reply {
        strip_reply_fallback(body)
    } else {
        body.to_owned()
    }
}

fn is_reply_content(
    content: &matrix_sdk::ruma::events::room::message::RoomMessageEventContent,
) -> bool {
    matches!(
        &content.relates_to,
        Some(matrix_sdk::ruma::events::room::message::Relation::Reply(_))
    )
}

fn strip_reply_fallback(body: &str) -> String {
    let stripped =
        matrix_sdk::ruma::events::room::message::sanitize::remove_plain_reply_fallback(body);
    if stripped.trim().is_empty() {
        body.to_owned()
    } else {
        stripped.to_owned()
    }
}

fn display_name_or_localpart(user_id: &ruma::UserId, display_name: Option<String>) -> String {
    display_name
        .filter(|name| !name.is_empty())
        .unwrap_or_else(|| user_id.localpart().to_string())
}

fn profile_display_name(
    user_id: &ruma::UserId,
    details: &TimelineDetails<matrix_sdk_ui::timeline::Profile>,
) -> String {
    let name = match details {
        TimelineDetails::Ready(profile) => profile
            .display_name
            .clone()
            .filter(|name| !name.is_empty())
            .map(|name| {
                if profile.display_name_ambiguous {
                    format!("{name} ({user_id})")
                } else {
                    name
                }
            }),
        _ => None,
    };
    name.unwrap_or_else(|| user_id.localpart().to_string())
}

fn sender_display_name(ev: &EventTimelineItem) -> String {
    profile_display_name(ev.sender(), ev.sender_profile())
}

fn render_membership_change(
    ev: &EventTimelineItem,
    ch: &matrix_sdk_ui::timeline::RoomMembershipChange,
    me: &str,
) -> String {
    let actor_is_me = !me.is_empty() && ev.sender().as_str() == me;
    render_membership_change_text(&sender_display_name(ev), actor_is_me, ch, me)
}

fn render_membership_change_text(
    actor: &str,
    actor_is_me: bool,
    ch: &matrix_sdk_ui::timeline::RoomMembershipChange,
    me: &str,
) -> String {
    use matrix_sdk::ruma::events::StateEventContentChange;
    use matrix_sdk_ui::timeline::MembershipChange as MC;

    let subject = display_name_or_localpart(ch.user_id(), ch.display_name());
    let subject_is_me = ch.user_id().as_str() == me;
    let actor_ref = if actor_is_me { "You" } else { actor };
    let reason = match ch.content() {
        StateEventContentChange::Original { content, .. } => {
            content.reason.clone().filter(|reason| !reason.is_empty())
        }
        _ => None,
    };
    let with_reason = |text: String| match &reason {
        Some(reason) => format!("{text} ({reason})"),
        None => text,
    };

    match ch.change() {
        Some(MC::Joined) => {
            if subject_is_me {
                "You joined the room".to_string()
            } else {
                format!("{subject} joined the room")
            }
        }
        Some(MC::Left) => {
            if subject_is_me {
                "You left the room".to_string()
            } else {
                format!("{subject} left the room")
            }
        }
        Some(MC::Invited) => {
            if subject_is_me && !actor_is_me {
                format!("{actor} invited you")
            } else {
                format!("{actor_ref} invited {subject}")
            }
        }
        Some(MC::Kicked) => with_reason(format!("{actor_ref} removed {subject}")),
        Some(MC::Banned) => with_reason(format!("{actor_ref} banned {subject}")),
        Some(MC::Unbanned) => format!("{actor_ref} unbanned {subject}"),
        Some(MC::InvitationAccepted) => {
            if subject_is_me {
                "You accepted the invite".to_string()
            } else {
                format!("{subject} accepted the invite")
            }
        }
        Some(MC::InvitationRejected) => {
            if subject_is_me {
                "You rejected the invite".to_string()
            } else {
                format!("{subject} rejected the invite")
            }
        }
        Some(MC::InvitationRevoked) => {
            format!("{actor_ref} revoked the invite for {subject}")
        }
        Some(MC::KickedAndBanned) => {
            with_reason(format!("{actor_ref} removed and banned {subject}"))
        }
        Some(MC::Knocked) => {
            if subject_is_me {
                "You knocked".to_string()
            } else {
                format!("{subject} knocked")
            }
        }
        Some(MC::KnockAccepted) => {
            if subject_is_me && !actor_is_me {
                format!("{actor} accepted you")
            } else {
                format!("{actor_ref} accepted {subject}")
            }
        }
        Some(MC::KnockDenied) => {
            if subject_is_me && !actor_is_me {
                format!("{actor} denied you")
            } else {
                format!("{actor_ref} denied {subject}")
            }
        }
        Some(MC::KnockRetracted) => {
            if subject_is_me {
                "You retracted your knock".to_string()
            } else {
                format!("{subject} retracted their knock")
            }
        }
        _ => format!("{subject} updated membership"),
    }
}

fn render_profile_change(
    ev: &EventTimelineItem,
    pc: &matrix_sdk_ui::timeline::MemberProfileChange,
    me: &str,
) -> String {
    let subject = if pc.user_id() == ev.sender() {
        sender_display_name(ev)
    } else {
        pc.user_id().localpart().to_string()
    };
    render_profile_change_text(&subject, pc.user_id().as_str() == me, pc)
}

fn render_profile_change_text(
    subject: &str,
    subject_is_me: bool,
    pc: &matrix_sdk_ui::timeline::MemberProfileChange,
) -> String {
    let name_ref = if subject_is_me { "You" } else { subject };
    let possessive = if subject_is_me { "your" } else { "their" };

    let mut parts: Vec<String> = Vec::new();

    if let Some(ch) = pc.displayname_change() {
        match (&ch.old, &ch.new) {
            (None, Some(new)) => {
                parts.push(format!("{name_ref} set {possessive} display name to \"{new}\""))
            }
            (Some(old), Some(new)) if old != new => {
                parts.push(format!(
                    "{name_ref} changed {possessive} display name from \"{old}\" to \"{new}\""
                ))
            }
            (Some(_), None) => {
                parts.push(format!("{name_ref} removed {possessive} display name"))
            }
            _ => {}
        }
    }

    if let Some(ch) = pc.avatar_url_change() {
        match (&ch.old, &ch.new) {
            (_, Some(_)) => parts.push(format!("{name_ref} changed {possessive} avatar")),
            (Some(_), None) => parts.push(format!("{name_ref} removed {possessive} avatar")),
            _ => {}
        }
    }

    if parts.is_empty() {
        format!("{subject} updated their profile")
    } else {
        parts.join(" ")
    }
}

fn history_visibility_label(
    visibility: &matrix_sdk::ruma::events::room::history_visibility::HistoryVisibility,
) -> String {
    use matrix_sdk::ruma::events::room::history_visibility::HistoryVisibility;

    match visibility {
        HistoryVisibility::Invited => "invited members".to_string(),
        HistoryVisibility::Joined => "joined members".to_string(),
        HistoryVisibility::Shared => "shared".to_string(),
        HistoryVisibility::WorldReadable => "world-readable".to_string(),
        _ => "custom".to_string(),
    }
}

fn join_rule_label(join_rule: &matrix_sdk::ruma::events::room::join_rules::JoinRule) -> String {
    use matrix_sdk::ruma::events::room::join_rules::JoinRule;

    match join_rule {
        JoinRule::Public => "public".to_string(),
        JoinRule::Invite => "invite-only".to_string(),
        JoinRule::Knock => "knock".to_string(),
        JoinRule::Private => "private".to_string(),
        JoinRule::Restricted(_) => "restricted".to_string(),
        JoinRule::KnockRestricted(_) => "knock-restricted".to_string(),
        _ => "custom".to_string(),
    }
}

fn map_other_state_type(s: &matrix_sdk_ui::timeline::OtherState) -> EventType {
    use matrix_sdk_ui::timeline::AnyOtherStateEventContentChange as A;

    match s.content() {
        A::RoomName(_) => EventType::RoomName,
        A::RoomTopic(_) => EventType::RoomTopic,
        A::RoomAvatar(_) => EventType::RoomAvatar,
        A::RoomEncryption(_) => EventType::RoomEncryption,
        A::RoomPinnedEvents(_) => EventType::RoomPinnedEvents,
        A::RoomPowerLevels(_) => EventType::RoomPowerLevels,
        A::RoomCanonicalAlias(_) => EventType::RoomCanonicalAlias,
        _ => EventType::OtherState,
    }
}

fn render_other_state(
    ev: &EventTimelineItem,
    s: &matrix_sdk_ui::timeline::OtherState,
    me: &str,
) -> String {
    let actor_is_me = !me.is_empty() && ev.sender().as_str() == me;
    render_other_state_text(&sender_display_name(ev), actor_is_me, s.content())
}

fn render_other_state_text(
    actor: &str,
    actor_is_me: bool,
    content: &matrix_sdk_ui::timeline::AnyOtherStateEventContentChange,
) -> String {
    use matrix_sdk::ruma::events::room::guest_access::GuestAccess;
    use matrix_sdk::ruma::events::room::history_visibility::HistoryVisibility;
    use matrix_sdk::ruma::events::room::join_rules::JoinRule;
    use matrix_sdk::ruma::events::StateEventContentChange;
    use matrix_sdk_ui::timeline::AnyOtherStateEventContentChange as A;

    let actor_ref = if actor_is_me { "You" } else { actor };
    let ty = content.event_type().to_string();

    // Drop MatrixRTC membership state spam
    if ty == "org.matrix.msc3401.call.member" || ty == "m.call.member" || ty == "m.rtc.member" {
        return String::new();
    }

    // The room upgrade banner already covers this
    if ty == "m.room.tombstone" {
        return String::new();
    }

    match content {
        A::RoomName(c) => {
            let (new_name, old_name) = match c {
                StateEventContentChange::Original { content, prev_content } => (
                    content.name.clone(),
                    prev_content.as_ref().and_then(|prev| prev.name.clone()),
                ),
                _ => (String::new(), None),
            };
            if new_name.is_empty() {
                format!("{actor_ref} removed the room name")
            } else if let Some(old_name) = old_name.filter(|old| !old.is_empty()) {
                if old_name == new_name {
                    format!("{actor_ref} changed the room name to {new_name}")
                } else {
                    format!("{actor_ref} changed the room name from {old_name} to {new_name}")
                }
            } else {
                format!("{actor_ref} changed the room name to {new_name}")
            }
        }
        A::RoomTopic(c) => {
            let (new_topic, old_topic) = match c {
                StateEventContentChange::Original { content, prev_content } => (
                    content.topic.clone(),
                    prev_content.as_ref().and_then(|prev| prev.topic.clone()),
                ),
                _ => (String::new(), None),
            };
            if new_topic.is_empty() {
                format!("{actor_ref} removed the room topic")
            } else if let Some(old_topic) = old_topic.filter(|old| !old.is_empty()) {
                if old_topic == new_topic {
                    format!("{actor_ref} changed the topic to {new_topic}")
                } else {
                    format!("{actor_ref} changed the topic from {old_topic} to {new_topic}")
                }
            } else {
                format!("{actor_ref} changed the topic to {new_topic}")
            }
        }
        A::RoomAvatar(c) => {
            let has_avatar = matches!(
                c,
                StateEventContentChange::Original { content, .. } if content.url.is_some()
            );
            if has_avatar {
                format!("{actor_ref} changed the room avatar")
            } else {
                format!("{actor_ref} removed the room avatar")
            }
        }
        A::RoomEncryption(_) => "Encryption enabled for this room".to_string(),
        A::RoomCreate(_) => format!("{actor_ref} created the room"),
        A::RoomGuestAccess(c) => {
            let allowed = matches!(
                c,
                StateEventContentChange::Original { content, .. }
                    if matches!(content.guest_access, GuestAccess::CanJoin)
            );
            if allowed {
                format!("{actor_ref} allowed guests to join the room")
            } else {
                format!("{actor_ref} forbade guests from joining the room")
            }
        }
        A::RoomHistoryVisibility(c) => {
            let label = match c {
                StateEventContentChange::Original { content, .. } => {
                    history_visibility_label(&content.history_visibility)
                }
                _ => "updated".to_string(),
            };
            format!("{actor_ref} changed the room history visibility to {label}")
        }
        A::RoomJoinRules(c) => {
            let label = match c {
                StateEventContentChange::Original { content, .. } => {
                    join_rule_label(&content.join_rule)
                }
                _ => "updated".to_string(),
            };
            format!("{actor_ref} changed the join rules to {label}")
        }
        A::RoomServerAcl(c) => {
            let deny: Vec<String> = match c {
                StateEventContentChange::Original { content, .. } => content.deny.clone(),
                _ => Vec::new(),
            };
            if deny.is_empty() {
                format!("{actor_ref} updated the server ACL")
            } else {
                let shown = deny.iter().take(3).cloned().collect::<Vec<_>>().join(", ");
                let extra = if deny.len() > 3 {
                    format!(" and {} more", deny.len() - 3)
                } else {
                    String::new()
                };
                format!("{actor_ref} updated the server ACL (denied: {shown}{extra})")
            }
        }
        A::RoomThirdPartyInvite(c) => {
            let display_name = match c {
                StateEventContentChange::Original { content, .. } => {
                    content.display_name.clone()
                }
                _ => String::new(),
            };
            if display_name.is_empty() {
                format!("{actor_ref} sent a third-party invite")
            } else {
                format!("{actor_ref} invited {display_name}")
            }
        }
        A::RoomPinnedEvents(c) => {
            let (new_pinned, old_pinned) = match c {
                StateEventContentChange::Original { content, prev_content } => (
                    content.pinned.clone(),
                    prev_content
                        .as_ref()
                        .and_then(|prev| prev.pinned.clone())
                        .unwrap_or_default(),
                ),
                _ => (Vec::new(), Vec::new()),
            };
            let added = new_pinned.iter().any(|id| !old_pinned.contains(id));
            let removed = old_pinned.iter().any(|id| !new_pinned.contains(id));
            match (added, removed) {
                (true, false) => format!("{actor_ref} pinned a message"),
                (false, true) => format!("{actor_ref} unpinned a message"),
                (true, true) => format!("{actor_ref} changed the pinned messages"),
                (false, false) => format!("{actor_ref} updated pinned messages"),
            }
        }
        A::RoomPowerLevels(c) => render_power_level_change(actor_ref, c),
        A::RoomCanonicalAlias(c) => {
            let (new_alias, old_alias) = match c {
                StateEventContentChange::Original { content, prev_content } => (
                    content.alias.clone(),
                    prev_content.as_ref().and_then(|prev| prev.alias.clone()),
                ),
                _ => (None, None),
            };
            match (old_alias, new_alias) {
                (_, None) => format!("{actor_ref} removed the main address"),
                (Some(old_alias), Some(new_alias)) if old_alias != new_alias => {
                    format!("{actor_ref} changed the main address from {old_alias} to {new_alias}")
                }
                (_, Some(new_alias)) => {
                    format!("{actor_ref} changed the main address to {new_alias}")
                }
            }
        }
        A::SpaceChild(_) => format!("{actor_ref} updated the space children"),
        A::SpaceParent(_) => format!("{actor_ref} updated the space parents"),
        A::PolicyRuleRoom(_) => format!("{actor_ref} updated the room rules"),
        A::PolicyRuleServer(_) => format!("{actor_ref} updated the server rules"),
        A::PolicyRuleUser(_) => format!("{actor_ref} updated the user rules"),
        _ => format!("{actor_ref} updated state: {ty}"),
    }
}

fn render_power_level_change(
    actor: &str,
    change: &matrix_sdk::ruma::events::StateEventContentChange<
        matrix_sdk::ruma::events::room::power_levels::RoomPowerLevelsEventContent,
    >,
) -> String {
    use matrix_sdk::ruma::events::StateEventContentChange;

    let StateEventContentChange::Original { content, prev_content } = change else {
        return format!("{actor} changed power levels");
    };
    let Some(prev) = prev_content.as_ref() else {
        return format!("{actor} changed power levels");
    };

    let mut changes: Vec<String> = Vec::new();

    let mut user_ids: Vec<_> = prev.users.keys().chain(content.users.keys()).collect();
    user_ids.sort();
    user_ids.dedup();
    for user_id in user_ids {
        let old = prev.users.get(user_id).copied().unwrap_or(prev.users_default);
        let new = content
            .users
            .get(user_id)
            .copied()
            .unwrap_or(content.users_default);
        if old != new {
            changes.push(format!(
                "{}'s power level from {old} to {new}",
                user_id.localpart()
            ));
        }
    }

    let mut event_types: Vec<_> = prev.events.keys().chain(content.events.keys()).collect();
    event_types.sort();
    event_types.dedup();
    for event_type in event_types {
        let old = prev
            .events
            .get(event_type)
            .copied()
            .unwrap_or(prev.events_default);
        let new = content
            .events
            .get(event_type)
            .copied()
            .unwrap_or(content.events_default);
        if old != new {
            changes.push(format!(
                "the {event_type} power level from {old} to {new}"
            ));
        }
    }

    let scalars: [(&str, ruma::Int, ruma::Int); 7] = [
        ("default power level", prev.users_default, content.users_default),
        (
            "default message power level",
            prev.events_default,
            content.events_default,
        ),
        (
            "default state power level",
            prev.state_default,
            content.state_default,
        ),
        ("invite power level", prev.invite, content.invite),
        ("kick power level", prev.kick, content.kick),
        ("ban power level", prev.ban, content.ban),
        ("redact power level", prev.redact, content.redact),
    ];
    for (label, old, new) in scalars {
        if old != new {
            changes.push(format!("the {label} from {old} to {new}"));
        }
    }

    if changes.is_empty() {
        format!("{actor} changed power levels")
    } else {
        format!("{actor} changed power levels: {}", changes.join("; "))
    }
}

fn _mxc_from_media_source(src: &matrix_sdk::ruma::events::room::MediaSource) -> Option<String> {
    use matrix_sdk::ruma::events::room::MediaSource as MS;
    match src {
        MS::Plain(mxc) => Some(mxc.to_string()),
        MS::Encrypted(file) => Some(file.url.to_string()),
    }
}

pub(crate) fn missing_reply_event_id(
    ev: &EventTimelineItem,
) -> Option<matrix_sdk::ruma::OwnedEventId> {
    if !ev.is_remote_event() {
        return None;
    }
    let TimelineItemContent::MsgLike(ml) = ev.content() else {
        return None;
    };
    let details = ml.in_reply_to.as_ref()?;
    use matrix_sdk_ui::timeline::TimelineDetails;
    if !matches!(details.event, TimelineDetails::Ready(_)) {
        return ev.event_id().map(ToOwned::to_owned);
    }
    None
}

pub(crate) fn map_timeline_item(
    item: &Arc<TimelineItem>,
    room_id: &OwnedRoomId,
    tl: &Arc<Timeline>,
    me: &str,
) -> Option<MessageEvent> {
    let ev = item.as_event()?;
    fetch_reply_if_needed(ev, tl);
    map_timeline_event(ev, room_id.as_str(), Some(&item.unique_id().0.to_string()), me)
}

pub(crate) fn map_live_location_share(s: &LiveLocationShare) -> LiveLocationShareInfo {
    let end_ms: u64 = s.beacon_info.ts.0.into();
    let timeout_ms: u64 = s
        .beacon_info
        .timeout
        .as_millis()
        .try_into()
        .unwrap_or(u64::MAX);
    LiveLocationShareInfo {
        user_id: s.user_id.to_string(),
        geo_uri: s
            .last_location
            .as_ref()
            .map(|l| l.location.uri.clone())
            .unwrap_or_default(),
        ts_ms: s.last_location.as_ref().map(|l| l.ts.0.into()).unwrap_or(0),
        is_live: s.beacon_info.is_live(),
        beacon_info_event_id: s.beacon_id.to_string(),
        end_timestamp_ms: end_ms.saturating_add(timeout_ms),
    }
}

pub(crate) fn map_live_location_vec_diff(
    diff: VectorDiff<LiveLocationShare>,
) -> Option<VectorDiff<LiveLocationShareInfo>> {
    Some(match diff {
        VectorDiff::Append { values } => VectorDiff::Append {
            values: values.iter().map(map_live_location_share).collect(),
        },
        VectorDiff::Insert { index, value } => VectorDiff::Insert {
            index,
            value: map_live_location_share(&value),
        },
        VectorDiff::Set { index, value } => VectorDiff::Set {
            index,
            value: map_live_location_share(&value),
        },
        VectorDiff::Remove { index } => VectorDiff::Remove { index },
        VectorDiff::PushBack { value } => VectorDiff::PushBack {
            value: map_live_location_share(&value),
        },
        VectorDiff::PopBack => VectorDiff::PopBack,
        VectorDiff::PushFront { value } => VectorDiff::PushFront {
            value: map_live_location_share(&value),
        },
        VectorDiff::PopFront => VectorDiff::PopFront,
        VectorDiff::Clear => VectorDiff::Clear,
        VectorDiff::Truncate { length } => VectorDiff::Truncate { length },
        VectorDiff::Reset { values } => VectorDiff::Reset {
            values: values.iter().map(map_live_location_share).collect(),
        },
    })
}

fn map_poll_state(state: &matrix_sdk_ui::timeline::PollState, me: &str) -> PollData {
    let results = state.results();

    let is_ended = results.end_time.is_some();

    let mut vote_counts: HashMap<String, u32> = HashMap::new();
    let mut my_votes: Vec<String> = Vec::new();

    for (answer_id, voters) in &results.votes {
        vote_counts.insert(answer_id.clone(), voters.len() as u32);

        if voters.iter().any(|u| u == me) {
            my_votes.push(answer_id.clone());
        }
    }

    let total_votes: u32 = vote_counts.values().sum();
    let max_votes = if is_ended {
        vote_counts.values().max().cloned().unwrap_or(0)
    } else {
        0
    };

    let options: Vec<PollOption> = results
        .answers
        .iter()
        .map(|a| {
            let count = *vote_counts.get(&a.id).unwrap_or(&0);
            PollOption {
                id: a.id.clone(),
                text: a.text.clone(),
                votes: count,
                is_selected: my_votes.contains(&a.id),
                is_winner: is_ended && count > 0 && count == max_votes,
            }
        })
        .collect();

    let kind = match results.kind {
        matrix_sdk::ruma::events::poll::start::PollKind::Disclosed => PollKind::Disclosed,
        matrix_sdk::ruma::events::poll::start::PollKind::Undisclosed => PollKind::Undisclosed,
        _ => PollKind::Disclosed,
    };

    PollData {
        question: results.question,
        kind,
        max_selections: results.max_selections as u32,
        options,
        votes: vote_counts,
        my_selections: my_votes,
        total_votes,
        is_ended,
    }
}

fn fetch_reply_if_needed(ei: &EventTimelineItem, tl: &Arc<Timeline>) {
    if let Some(eid) = missing_reply_event_id(ei) {
        let tlc = tl.clone();
        spawn_detached!(async move {
            let _ = tlc.fetch_details_for_event(eid.as_ref()).await;
        });
    }
}

fn is_live_location_start(state: &AnySyncStateEvent) -> bool {
    matches!(
        state,
        AnySyncStateEvent::BeaconInfo(beacon)
            if beacon.as_original().is_some_and(|orig| orig.content.live)
    )
}

fn should_filter_notification_event(ev: &AnySyncTimelineEvent) -> bool {
    match ev {
        AnySyncTimelineEvent::State(state) => !is_live_location_start(state),
        // A running share pings every few seconds; only its start notifies.
        AnySyncTimelineEvent::MessageLike(m) => match m {
            AnySyncMessageLikeEvent::Beacon(_) => true,
            AnySyncMessageLikeEvent::RoomMessage(rm) => rm
                .as_original()
                .is_some_and(|orig| is_verification_request(&orig.content.msgtype)),
            _ => false,
        },
    }
}

async fn count_visible_room_view(tl: &Arc<Timeline>, rid: &OwnedRoomId, me: &str) -> usize {
    let items = tl.items().await;

    items
        .iter()
        .filter_map(|it| {
            let ev = it.as_event()?;
            let item_id = it.unique_id().0.to_string();

            // Use your existing mapper so "visible" matches Kotlin.
            let mapped = map_timeline_event(ev, rid.as_str(), Some(&item_id), me)?;

            // Room view hides thread replies.
            if mapped.thread_root_event_id.is_some() {
                return None;
            }
            Some(())
        })
        .count()
}

async fn paginate_backwards_visible(
    tl: &Arc<Timeline>,
    rid: &OwnedRoomId,
    me: &str,
    want_more_visible: usize,
) -> bool {
    const CHUNK: u16 = 20;
    const MAX_ROUNDS: u8 = 8;

    let before = count_visible_room_view(tl, rid, me).await;
    let target = before.saturating_add(want_more_visible);

    let mut hit_start = false;

    for _ in 0..MAX_ROUNDS {
        hit_start = tl.paginate_backwards(CHUNK).await.unwrap_or(false);

        let after = count_visible_room_view(tl, rid, me).await;
        if after >= target || hit_start {
            break;
        }
    }

    hit_start
}

async fn count_thread_items(tl: &Arc<Timeline>, rid: &OwnedRoomId, me: &str) -> usize {
    tl.items()
        .await
        .iter()
        .filter_map(|item| item.as_event())
        .filter(|ev| map_timeline_event(ev, rid.as_str(), None, me).is_some())
        .count()
}

async fn paginate_thread_items(
    tl: &Arc<Timeline>,
    rid: &OwnedRoomId,
    me: &str,
    want_more: usize,
) -> bool {
    const CHUNK: u16 = 20;
    const MAX_ROUNDS: u8 = 8;

    let before = count_thread_items(tl, rid, me).await;
    let target = before.saturating_add(want_more);

    let mut hit_start = false;

    for _ in 0..MAX_ROUNDS {
        hit_start = tl.paginate_backwards(CHUNK).await.unwrap_or(false);

        let after = count_thread_items(tl, rid, me).await;
        if after >= target || hit_start {
            break;
        }
    }

    hit_start
}

fn classify_notification_kind_and_expiry(
    ev: &AnySyncTimelineEvent,
) -> (NotificationKind, Option<u64>) {
    use ruma::events::rtc::notification::NotificationType as RtcType;

    match ev {
        AnySyncTimelineEvent::MessageLike(m) => match m {
            AnySyncMessageLikeEvent::Reaction(_) => (NotificationKind::Reaction, None),
            AnySyncMessageLikeEvent::RtcNotification(rtc) => {
                if let Some(o) = rtc.as_original() {
                    let expires_at_ms: u64 = o
                        .content
                        .expiration_ts(o.origin_server_ts, None)
                        .get()
                        .into();

                    let kind = match o.content.notification_type {
                        RtcType::Ring => NotificationKind::CallRing,
                        _ => NotificationKind::CallNotify,
                    };
                    (kind, Some(expires_at_ms))
                } else {
                    (NotificationKind::CallNotify, None)
                }
            }
            AnySyncMessageLikeEvent::CallNotify(_) => (NotificationKind::CallNotify, None),
            AnySyncMessageLikeEvent::CallInvite(_) => (NotificationKind::CallInvite, None),
            _ => (NotificationKind::Message, None),
        },
        AnySyncTimelineEvent::State(ev) => {
            if is_live_location_start(ev) {
                (NotificationKind::Message, None)
            } else {
                (NotificationKind::StateEvent, None)
            }
        }
    }
}

fn notification_text(value: &serde_json::Value) -> Option<String> {
    match value {
        serde_json::Value::String(text) if !text.trim().is_empty() => Some(text.clone()),
        serde_json::Value::Object(map) => [
            "body",
            "question",
            "text",
            "m.text",
            "org.matrix.msc1767.text",
            "org.matrix.msc1767.message",
            "org.matrix.msc1767.emote",
            "org.matrix.msc3488.location",
            "org.matrix.msc3672.beacon",
            "description",
            "name",
            "filename",
            "topic",
        ]
        .iter()
        .find_map(|key| map.get(*key).and_then(notification_text)),
        _ => None,
    }
}

fn raw_notification_content(item: &NotificationItem) -> Option<serde_json::Value> {
    let raw = match &item.raw_event {
        matrix_sdk_ui::notification_client::RawNotificationEvent::Timeline(raw) => raw.json().get(),
        matrix_sdk_ui::notification_client::RawNotificationEvent::Invite(_) => return None,
    };
    let value: serde_json::Value = serde_json::from_str(raw).ok()?;
    value.get("content").cloned()
}

fn classify_notification_content(
    ev: &AnySyncTimelineEvent,
    item: &NotificationItem,
) -> NotificationContent {
    let content = raw_notification_content(item);

    fn text_at(content: &Option<serde_json::Value>, keys: &[&str]) -> Option<String> {
        let c = content.as_ref()?;
        keys.iter()
            .find_map(|k| c.get(*k).and_then(notification_text))
    }

    let AnySyncTimelineEvent::MessageLike(m) = ev else {
        let AnySyncTimelineEvent::State(state) = ev else {
            return NotificationContent::unknown();
        };
        if !is_live_location_start(state) {
            return NotificationContent::unknown();
        }
        return NotificationContent::location(String::new(), true);
    };

    match m {
        AnySyncMessageLikeEvent::RoomMessage(ev) => {
            let Some(orig) = ev.as_original() else {
                return NotificationContent::unknown();
            };
            let is_reply = is_reply_content(&orig.content);

            if let Some(attachment) = extract_attachment(&orig.content.msgtype) {
                let is_voice = attachment.is_voice.unwrap_or(false)
                    || matches!(
                        &orig.content.msgtype,
                        matrix_sdk::ruma::events::room::message::MessageType::Audio(c)
                            if c.voice.is_some()
                    );
                let mut attachment = attachment;
                attachment.is_voice = Some(is_voice);
                return NotificationContent::media(
                    &attachment,
                    reply_body(orig.content.body(), is_reply),
                );
            }

            if let matrix_sdk::ruma::events::room::message::MessageType::Location(loc) =
                &orig.content.msgtype
            {
                return NotificationContent::location(loc.geo_uri.clone(), false);
            }

            let formatted_body = match &orig.content.msgtype {
                matrix_sdk::ruma::events::room::message::MessageType::Text(c) => {
                    c.formatted.as_ref().map(|f| f.body.clone())
                }
                matrix_sdk::ruma::events::room::message::MessageType::Notice(c) => {
                    c.formatted.as_ref().map(|f| f.body.clone())
                }
                matrix_sdk::ruma::events::room::message::MessageType::Emote(c) => {
                    c.formatted.as_ref().map(|f| f.body.clone())
                }
                _ => None,
            };
            let formatted_body = if is_reply {
                formatted_body.map(|html| strip_reply_fallback_html(&html))
            } else {
                formatted_body
            };

            NotificationContent::text(reply_body(orig.content.body(), is_reply), formatted_body)
        }
        AnySyncMessageLikeEvent::Reaction(ev) => {
            let Some(orig) = ev.as_original() else {
                return NotificationContent::unknown();
            };
            NotificationContent::reaction(orig.content.relates_to.key.as_str().to_owned())
        }
        AnySyncMessageLikeEvent::CallInvite(_) => NotificationContent::call(true),
        AnySyncMessageLikeEvent::CallNotify(_) | AnySyncMessageLikeEvent::RtcNotification(_) => {
            NotificationContent::call(false)
        }
        AnySyncMessageLikeEvent::PollStart(_) | AnySyncMessageLikeEvent::UnstablePollStart(_) => {
            NotificationContent::poll(
                text_at(
                    &content,
                    &[
                        "m.poll",
                        "m.poll.start",
                        "org.matrix.msc3381.poll.start",
                        "question",
                    ],
                )
                .unwrap_or_default(),
                false,
            )
        }
        AnySyncMessageLikeEvent::PollEnd(_) | AnySyncMessageLikeEvent::UnstablePollEnd(_) => {
            NotificationContent::poll(
                text_at(
                    &content,
                    &[
                        "m.poll",
                        "m.poll.end",
                        "org.matrix.msc3381.poll.end",
                        "question",
                    ],
                )
                .unwrap_or_default(),
                true,
            )
        }
        AnySyncMessageLikeEvent::Sticker(ev) => {
            let Some(orig) = ev.as_original() else {
                return NotificationContent::unknown();
            };
            NotificationContent::sticker(&extract_sticker(&orig.content))
        }
        // MSC3489. The catch-all probe below cannot tell a beacon from a plain
        // location: a beacon carries its coordinates under
        // "org.matrix.msc3488.location" and has no "m.beacon" key of its own, so
        // the flag it derives always came out false and live location announced
        // itself as a one-off location share.
        AnySyncMessageLikeEvent::Beacon(ev) => {
            let Some(orig) = ev.as_original() else {
                return NotificationContent::unknown();
            };
            NotificationContent::location(orig.content.location.uri.to_owned(), true)
        }
        _ => {
            let geo_uri = text_at(&content, &["m.location", "org.matrix.msc3488.location"]);
            if geo_uri.is_some() {
                return NotificationContent::location(geo_uri.unwrap_or_default(), false);
            }
            NotificationContent::unknown()
        }
    }
}

fn notification_thread_id(item: &NotificationItem) -> Option<String> {
    item.thread_id
        .as_ref()
        .map(|thread_id| thread_id.to_string())
        .or_else(|| {
            let content = raw_notification_content(item)?;
            let relates = content.get("m.relates_to")?;
            if relates.get("rel_type")?.as_str()? != "m.thread" {
                return None;
            }
            relates.get("event_id")?.as_str().map(ToOwned::to_owned)
        })
}

pub fn map_notification_item_to_rendered(
    rid: &ruma::OwnedRoomId,
    eid: &ruma::OwnedEventId,
    item: &NotificationItem,
    call_is_audio: Option<bool>,
) -> Option<RenderedNotification> {
    let room_name = item.room_computed_display_name.clone();
    let sender_user_id = item.event.sender().to_string();
    let ts_ms: u64 = notification_event_ts_ms(&item.event);
    let is_dm = item.is_direct_message_room;

    let mut sender = item
        .sender_display_name
        .clone()
        .unwrap_or_else(|| item.event.sender().localpart().to_string());

    let mut kind = NotificationKind::Message;
    let mut expires_at_ms: Option<u64> = None;
    let mut content = NotificationContent::unknown();

    if let NotificationEvent::Timeline(tl) = &item.event {
        let ev = tl.as_ref();

        if should_filter_notification_event(ev) {
            return None;
        }

        let (k, exp) = classify_notification_kind_and_expiry(ev);
        kind = k;
        expires_at_ms = exp;

        content = classify_notification_content(ev, item);
    }

    if let NotificationEvent::Invite(invite) = &item.event {
        kind = NotificationKind::Invite;
        sender = item
            .sender_display_name
            .clone()
            .unwrap_or_else(|| invite.sender.to_string());
        content = NotificationContent::invite();
    }

    Some(RenderedNotification {
        room_id: rid.to_string(),
        event_id: eid.to_string(),
        room_name,
        sender,
        sender_user_id,
        content,
        is_noisy: item.is_noisy.unwrap_or(false),
        has_mention: item.has_mention.unwrap_or(false),
        is_dm,
        ts_ms,
        kind,
        call_is_audio,
        thread_id: notification_thread_id(item),
        expires_at_ms,
        sender_avatar_url: item.sender_avatar_url.clone(),
        room_avatar_url: item.room_avatar_url.clone(),
    })
}

fn notification_event_ts_ms(ev: &NotificationEvent) -> u64 {
    match ev {
        NotificationEvent::Timeline(timeline_ev) => timeline_ev.origin_server_ts().get().into(),
        NotificationEvent::Invite(_) => now_ms(),
    }
}

pub struct ElementCallCapabilitiesProvider {}
impl CapabilitiesProvider for ElementCallCapabilitiesProvider {
    fn acquire_capabilities(
        &self,
        requested: Capabilities,
    ) -> impl Future<Output = Capabilities> + Send {
        async move { requested }
    }
}

#[cfg(test)]
mod media_cache_naming_tests {
    use super::download_cache_file;
    use std::path::Path;

    #[test]
    fn different_media_never_share_a_cache_path() {
        let dir = Path::new("/cache");
        let first = download_cache_file(dir, "mxc://server/a", Some("sticker.bin"), "sticker.bin");
        let second = download_cache_file(dir, "mxc://server/b", Some("sticker.bin"), "sticker.bin");
        assert_ne!(first, second);
    }

    #[test]
    fn one_media_keeps_one_cache_path() {
        let dir = Path::new("/cache");
        let first = download_cache_file(dir, "mxc://server/a", None, "sticker.bin");
        let again = download_cache_file(dir, "mxc://server/a", None, "sticker.bin");
        assert_eq!(first, again);
    }
}

#[cfg(test)]
mod reply_fallback_tests {
    use super::{reply_body, strip_reply_fallback_html};

    #[test]
    fn edited_reply_fallback_is_removed() {
        let html = "<mx-reply><blockquote><a href=\"https://matrix.to/#/!r/$e?via=x\">In reply to</a> <a href=\"https://matrix.to/#/@a:b\">A</a><br>quoted</blockquote></mx-reply>answer";
        assert_eq!(strip_reply_fallback_html(html), "answer");
    }

    #[test]
    fn stacked_reply_fallback_is_removed() {
        let html = "<mx-reply><blockquote>In reply to</blockquote></mx-reply><mx-reply><blockquote>In reply to</blockquote></mx-reply>answer";
        assert_eq!(strip_reply_fallback_html(html), "answer");
    }

    #[test]
    fn localized_wrapped_fallback_is_removed() {
        let html = "<mx-reply><blockquote><a href=\"https://matrix.to/#/!r/$e\">Als Antwort auf</a><br>zitiert</blockquote></mx-reply>antwort";
        assert_eq!(strip_reply_fallback_html(html), "antwort");
    }

    #[test]
    fn sanitized_edit_fallback_is_removed() {
        use matrix_sdk::ruma::events::room::message::{MessageType, RoomMessageEventContent};
        use matrix_sdk::ruma::html::{HtmlSanitizerMode, RemoveReplyFallback};

        let mut content: RoomMessageEventContent = serde_json::from_value(serde_json::json!({
            "msgtype": "m.text",
            "body": "> <@a101.b202:matrix.org> quoted\n\nanswer",
            "format": "org.matrix.custom.html",
            "formatted_body": "<mx-reply><blockquote><a href=\"https://matrix.to/#/!r/$e\">In reply to</a> <a href=\"https://matrix.to/#/@a101.b202:matrix.org\">A101</a><br />quoted</blockquote></mx-reply>answer"
        }))
        .unwrap();

        content.sanitize(HtmlSanitizerMode::Compat, RemoveReplyFallback::No);

        let MessageType::Text(text) = &content.msgtype else {
            panic!("expected a text message");
        };
        let html = &text.formatted.as_ref().unwrap().body;
        assert_eq!(strip_reply_fallback_html(html), "answer");
    }

    #[test]
    fn nested_blockquote_fallback_is_removed() {
        let html = "<blockquote><a href=\"https://matrix.to/#/!r/$e\">In reply to</a><br><blockquote>older</blockquote></blockquote>answer";
        assert_eq!(strip_reply_fallback_html(html), "answer");
    }

    #[test]
    fn user_blockquote_is_kept() {
        let html = "<blockquote>quoted</blockquote>answer";
        assert_eq!(strip_reply_fallback_html(html), html);
    }

    #[test]
    fn quote_is_kept_for_non_replies() {
        let body = "> quoted\nanswer";
        assert_eq!(reply_body(body, false), body);
    }

    #[test]
    fn fallback_is_removed_for_replies() {
        let body = "> <@a:b> quoted\n> lines\n\nanswer";
        assert_eq!(reply_body(body, true), "answer");
    }
}
