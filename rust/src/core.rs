use std::{
    collections::{BTreeSet, HashMap, HashSet},
    sync::{Arc, Mutex},
    time::Duration,
};

use futures_util::StreamExt;

use matrix_sdk::{
    Client as SdkClient, EncryptionState, Room, RoomDisplayName, RoomMemberships, RoomState,
    deserialized_responses::SyncOrStrippedState,
    notification_settings::RoomNotificationMode,
    ruma::{
        EventId, MatrixToUri, OwnedDeviceId, OwnedEventId, OwnedRoomAliasId, OwnedRoomId, OwnedRoomOrAliasId,
        OwnedServerName, OwnedUserId, RoomVersionId, SpaceChildOrder, UInt, UserId,
        api::client::{
            directory::get_public_rooms_filtered,
            presence::{get_presence::v3 as get_presence_v3, set_presence::v3 as set_presence_v3},
            receipt::create_receipt::v3::ReceiptType,
            room::{Visibility, upgrade_room::v3 as upgrade_room_v3},
            uiaa::{EmailUserIdentifier, MatrixUserIdentifier, PhoneNumberUserIdentifier},
        },
        directory::{Filter, PublicRoomsChunk, RoomTypeFilter},
        html::{Html, NodeRef},
        matrix_uri::MatrixId,
        events::{
            AnyGlobalAccountDataEventContent, AnyMessageLikeEventContent, GlobalAccountDataEventType,
            Mentions,
            ignored_user_list::IgnoredUserListEventContent,
            invite_permission_config::InvitePermissionConfigEventContent,
            key::verification::request::ToDeviceKeyVerificationRequestEvent,
            key_backup::KeyBackupEventContent,
            poll::{
                unstable_end::UnstablePollEndEventContent,
                unstable_response::UnstablePollResponseEventContent,
            },
            receipt::{ReceiptThread, ReceiptType as EventsReceiptType},
            room::{
                EncryptedFile, ImageInfo, MediaSource,
                avatar::{ImageInfo as AvatarImageInfo, RoomAvatarEventContent},
                message::{
                    AudioInfo, AudioMessageEventContent, FileMessageEventContent,
                    ImageMessageEventContent, LocationMessageEventContent, MessageType,
                    RoomMessageEventContent, RoomMessageEventContentWithoutRelation as MsgNoRel,
                    SyncRoomMessageEvent, VideoInfo, VideoMessageEventContent,
                },
                name::RoomNameEventContent,
                pinned_events::RoomPinnedEventsEventContent,
                power_levels::UserPowerLevel,
                tombstone::RoomTombstoneEventContent,
                topic::RoomTopicEventContent,
            },
            space::child::SpaceChildEventContent,
        },
        presence::PresenceState,
        room::{JoinRuleSummary, RoomType},
        serde::Raw,
    },
};
use matrix_sdk::room::RoomMemberRole;
use matrix_sdk_ui::{
    eyeball_im::{Vector, VectorDiff},
    room_list_service::RoomListItem,
    spaces::SpaceService,
    sync_service::SyncService,
    timeline::{RoomExt as _, Timeline, TimelineEventFocusThreadMode, TimelineFocus, TimelineReadReceiptTracking},
};
use serde_json;
use tracing::warn;

use crate::{
    ActionAvailability, ActionPresentation, AttachmentInfo, AttachmentKind, ChangePasswordKind, ChangePasswordOutcome, DeviceSummary, DirectoryUser,
    FfiError, FfiPushRule, FfiPushRuleKind, FfiRoomNotificationMode, FfiStoreSizes, ForwardResult, ImagePackSummary,
    KnockRequestSummary, LinkPreview, MediaPreviewMode, MemberActionState, MemberRole, MemberSummary,
    MessageActionState, MessageEvent, MessageSendType, MutualRooms, OwnProfile, OwnReceipt, PasswordLoginKind,
    PollDefinition, PollKind, PredecessorRoomInfo, Presence, PresenceInfo, ProfileCard,
    ProfileColorScheme, ProfileField,
    PublicRoom,
    PublicRoomsPage, ReactionSummary, RecentEmojiEntry, RoomActionState, RoomCallState,
    RoomDirectoryVisibility, RoomHistoryVisibility, RoomInfoSnapshot, RoomJoinRule, RoomListEntry,
    RoomListMembership, RoomPowerLevelChanges, RoomPowerLevels, RoomPreview, RoomPreviewMembership,
    RoomSummary, RoomTags, RoomUpgradeLinks, RoomHeroInfo, SearchHit, SearchPage, SeenByEntry,
    SendState,
    SendUpdate, SpaceChildInfo, SpaceHierarchyPage, SpaceInfo, SpaceParentInfo, SpaceSection,
    SpaceUnread, SuccessorRoomInfo, ThreadSummary, ThreadUnreadCount, UnreadStats,
    VerificationInboxObserver, build_unstable_poll_content, latest_room_event_for,
    map_event_id_via_timeline, map_timeline_event, map_timeline_item,
    paginate_backwards_visible, search_hit_from_event, timeline_event_filter,
};

const REACTION_NOTIFY_RULE_ID: &str = "org.mlm.mages.reaction.notify";

/// MSC4027 caps the optional reaction `shortcode` at 100 bytes; longer values
/// are dropped rather than sent, since the spec has servers reject them.
const MSC4027_SHORTCODE_MAX_BYTES: usize = 100;

/// MSC4027's unstable field name for the reaction shortcode, which sits at the
/// root of the event content rather than inside `m.relates_to`.
const MSC4027_SHORTCODE_FIELD: &str = "com.beeper.reaction.shortcode";

/// Client convention (Commet) for an MSC4133 profile banner image.
pub(crate) const PROFILE_BANNER_FIELD: &str = "chat.commet.profile_banner";

/// Client convention (Commet) for the seed colour a member profile is themed
/// with: an object of `color` (hex) and `brightness` (`dark` or `light`).
pub(crate) const PROFILE_COLOR_SCHEME_FIELD: &str = "chat.commet.profile_color_scheme";

const SEARCH_HIT_LOAD_CONCURRENCY: usize = 8;

const PROFILE_PRONOUN_SUMMARY_MAX_CHARS: usize = 16;
const PROFILE_PRONOUNS_MAX: usize = 8;

type ProfileResponse = matrix_sdk::ruma::api::client::profile::get_profile::v3::Response;

fn ffi_member_summary(m: &matrix_sdk::BaseRoomMember, me: Option<&UserId>) -> MemberSummary {
    let sdk_power_level = m.power_level();
    let power_level = match sdk_power_level {
        UserPowerLevel::Infinite => INFINITE_POWER_LEVEL,
        UserPowerLevel::Int(value) => ui_power_level(value.into()),
        _ => 0,
    };
    let role = map_member_role(
        RoomMemberRole::suggested_role_for_power_level(sdk_power_level),
        power_level,
    );
    MemberSummary {
        user_id: m.user_id().to_string(),
        display_name: m.display_name().map(|n| n.to_string()),
        avatar_url: m.avatar_url().map(|u| u.to_string()),
        is_me: me.is_some_and(|u| u == m.user_id()),
        membership: m.membership().to_string(),
        status_emoji: m.status().map(|s| s.emoji.clone()),
        status_text: m.status().map(|s| s.text.clone()),
        call_joined_ts_ms: m
            .call()
            .and_then(|c| c.call_joined_ts)
            .map(|ts| i64::from(ts.get()) * 1000),
        power_level,
        role,
    }
}

fn ffi_hero_info(hero: matrix_sdk::RoomHeroWithProfile) -> RoomHeroInfo {
    RoomHeroInfo {
        user_id: hero.user_id.to_string(),
        display_name: hero.display_name,
        avatar_url: hero.avatar_url.map(|u| u.to_string()),
        status_emoji: hero.status.as_ref().map(|s| s.emoji.clone()),
        status_text: hero.status.as_ref().map(|s| s.text.clone()),
        call_joined_ts_ms: hero
            .call
            .and_then(|c| c.call_joined_ts)
            .map(|ts| i64::from(ts.get()) * 1000),
    }
}

use crate::{
    RoomProfile,
    errors::{IntoFfi, OptionFfi, ffi_err},
    safe_call,
};

#[cfg(not(target_family = "wasm"))]
macro_rules! spawn_detached_core {
    ($fut:expr) => {{
        let _ = tokio::spawn($fut);
    }};
}
#[cfg(target_family = "wasm")]
macro_rules! spawn_detached_core {
    ($fut:expr) => {{
        wasm_bindgen_futures::spawn_local($fut);
    }};
}

async fn timeout_compat<F, T>(dur: Duration, fut: F) -> Result<T, ()>
where
    F: std::future::Future<Output = T>,
{
    use futures_util::future::{Either, select};
    futures_util::pin_mut!(fut);
    let sleeper = matrix_sdk::sleep::sleep(dur);
    futures_util::pin_mut!(sleeper);
    match select(fut, sleeper).await {
        Either::Left((v, _)) => Ok(v),
        Either::Right((_, _)) => Err(()),
    }
}

pub(crate) const INFINITE_POWER_LEVEL: i64 = i32::MAX as i64;
const SUPERADMIN_POWER_LEVEL: i64 = 150;

fn ui_power_level(level: i64) -> i64 {
    level.clamp(i32::MIN as i64, INFINITE_POWER_LEVEL)
}

pub(crate) fn map_member_role(role: RoomMemberRole, power_level: i64) -> MemberRole {
    match role {
        RoomMemberRole::Creator => MemberRole::Creator,
        RoomMemberRole::Administrator if power_level >= SUPERADMIN_POWER_LEVEL => MemberRole::Owner,
        RoomMemberRole::Administrator => MemberRole::Admin,
        RoomMemberRole::Moderator => MemberRole::Moderator,
        RoomMemberRole::User => MemberRole::User,
    }
}

#[cfg(test)]
mod member_role_tests {
    use super::*;

    #[test]
    fn suggested_role_stays_authoritative() {
        assert_eq!(MemberRole::User, map_member_role(RoomMemberRole::User, 123));
        assert_eq!(MemberRole::Moderator, map_member_role(RoomMemberRole::Moderator, 1));
        assert_eq!(MemberRole::Admin, map_member_role(RoomMemberRole::Administrator, 100));
        assert_eq!(MemberRole::Owner, map_member_role(RoomMemberRole::Administrator, 150));
        assert_eq!(MemberRole::Creator, map_member_role(RoomMemberRole::Creator, 0));
    }
}

/// The power level to treat `user_id` as having in `room`.
///
/// From room version 12 the creator is given infinite power and must not appear in the
/// `users` map, so a plain lookup there reports 0 for the creator of a modern room.
pub(crate) fn effective_user_level(
    room: &matrix_sdk::Room,
    power_levels: &matrix_sdk::ruma::events::room::power_levels::RoomPowerLevels,
    user_id: &matrix_sdk::ruma::UserId,
) -> i64 {
    let is_creator = room
        .creators()
        .is_some_and(|creators| creators.iter().any(|creator| creator == user_id));
    let is_modern_version = room
        .version()
        .is_some_and(|version| version >= matrix_sdk::ruma::RoomVersionId::V12);

    if is_creator && is_modern_version {
        return INFINITE_POWER_LEVEL;
    }

    power_levels
        .users
        .get(user_id)
        .copied()
        .map(i64::from)
        .unwrap_or(0)
}

pub fn room_list_membership(room: &matrix_sdk::Room) -> RoomListMembership {
    use matrix_sdk::RoomState;
    match room.state() {
        RoomState::Joined => RoomListMembership::Joined,
        RoomState::Invited => RoomListMembership::Invited,
        RoomState::Left => RoomListMembership::Left,
        RoomState::Knocked => RoomListMembership::Knocked,
        RoomState::Banned => RoomListMembership::Banned,
    }
}

const MATRIX_TO_PREFIX: &str = "https://matrix.to/#/";

/// The plain-text body drops user IDs and keeps only the display name, so the HTML is
/// the only place they survive.
fn mentioned_user_ids(formatted_body: Option<&str>) -> BTreeSet<OwnedUserId> {
    let mut user_ids = BTreeSet::new();
    let Some(html) = formatted_body.filter(|html| html.contains(MATRIX_TO_PREFIX)) else {
        return user_ids;
    };

    fn collect(node: NodeRef, user_ids: &mut BTreeSet<OwnedUserId>) {
        if let Some(element) = node.as_element() {
            match element.name.local.as_ref() {
                "code" | "pre" | "mx-reply" => return,
                "a" => {
                    if let Some(href) = element.attrs.borrow().iter().find(|attr| attr.name.local.as_ref() == "href")
                        && let Ok(uri) = MatrixToUri::parse(href.value.as_ref())
                        && let MatrixId::User(user_id) = uri.id()
                    {
                        user_ids.insert(user_id.clone());
                    }
                }
                _ => {}
            }
        }
        for child in node.children() {
            collect(child, user_ids);
        }
    }

    for node in Html::parse(html).children() {
        collect(node, &mut user_ids);
    }
    user_ids
}

const ROOM_MENTION_ANCHOR: &str = "<a href=\"mages://room-mention\">";

fn clean_room_mention(html: &str) -> String {
    let mut out = String::with_capacity(html.len());
    let mut rest = html;
    while let Some(index) = rest.find(ROOM_MENTION_ANCHOR) {
        out.push_str(&rest[..index]);
        let after = &rest[index + ROOM_MENTION_ANCHOR.len()..];
        if let Some(end) = after.find("</a>") {
            out.push_str(&after[..end]);
            rest = &after[end + 4..];
        } else {
            out.push_str(after);
            rest = "";
        }
    }
    out.push_str(rest);
    out
}

fn cleaned_formatted_body(formatted_body: Option<&str>) -> Option<String> {
    formatted_body.map(clean_room_mention)
}

fn normalize_hex_color(raw: &str) -> Option<String> {
    let hex = raw.trim().trim_start_matches('#');
    let expanded = match hex.len() {
        3 => hex.chars().flat_map(|c| [c, c]).collect::<String>(),
        6 => hex.to_owned(),
        _ => return None,
    };
    expanded
        .chars()
        .all(|c| c.is_ascii_hexdigit())
        .then(|| format!("#{expanded}"))
}

fn mentions_room(formatted_body: Option<&str>) -> bool {
    formatted_body
        .map(|body| body.contains(ROOM_MENTION_ANCHOR))
        .unwrap_or(false)
}

fn mentions_for(body: &str, formatted_body: Option<&str>) -> Option<Mentions> {
    let user_ids = mentioned_user_ids(formatted_body);
    let room = mentions_room(formatted_body);
    if user_ids.is_empty() && !room {
        return None;
    }
    let mut mentions = Mentions::with_user_ids(user_ids);
    mentions.room = room;
    Some(mentions)
}

fn text_content_no_rel(body: &str, formatted_body: Option<&str>) -> MsgNoRel {
    let cleaned = cleaned_formatted_body(formatted_body);
    let mut content = match cleaned.as_deref() {
        Some(fmt) => MsgNoRel::text_html(body, fmt),
        None => MsgNoRel::text_plain(body),
    };
    if let Some(mentions) = mentions_for(body, formatted_body) {
        content = content.add_mentions(mentions);
    }
    content
}

fn typed_content(
    body: &str,
    formatted_body: Option<&str>,
    send_type: MessageSendType,
) -> RoomMessageEventContent {
    let cleaned = cleaned_formatted_body(formatted_body);
    let mut content = match (cleaned.as_deref(), send_type) {
        (Some(fmt), MessageSendType::Text) => RoomMessageEventContent::text_html(body, fmt),
        (None, MessageSendType::Text) => RoomMessageEventContent::text_plain(body),
        (Some(fmt), MessageSendType::Emote) => RoomMessageEventContent::emote_html(body, fmt),
        (None, MessageSendType::Emote) => RoomMessageEventContent::emote_plain(body),
    };
    if let Some(mentions) = mentions_for(body, formatted_body) {
        content = content.add_mentions(mentions);
    }
    content
}

fn typed_content_no_rel(
    body: &str,
    formatted_body: Option<&str>,
    send_type: MessageSendType,
) -> MsgNoRel {
    let cleaned = cleaned_formatted_body(formatted_body);
    let mut content = match (cleaned.as_deref(), send_type) {
        (Some(fmt), MessageSendType::Text) => MsgNoRel::text_html(body, fmt),
        (None, MessageSendType::Text) => MsgNoRel::text_plain(body),
        (Some(fmt), MessageSendType::Emote) => MsgNoRel::emote_html(body, fmt),
        (None, MessageSendType::Emote) => MsgNoRel::emote_plain(body),
    };
    if let Some(mentions) = mentions_for(body, formatted_body) {
        content = content.add_mentions(mentions);
    }
    content
}

fn endpoint_unavailable(error: &matrix_sdk::HttpError) -> bool {
    use matrix_sdk::ruma::api::error::ErrorKind;

    matches!(
        error.as_client_api_error().and_then(|api| api.error_kind()),
        Some(ErrorKind::Unrecognized) | Some(ErrorKind::NotFound)
    )
}

/// MSC4171. Only valid for rooms we are in, since the server summary has no member hints.
pub(crate) fn human_member_count(room: &Room, joined: u64) -> u64 {
    let service_members = room
        .service_members()
        .map(|members| members.len())
        .unwrap_or_default() as u64;
    joined.saturating_sub(service_members)
}

fn media_preview_mode(
    previews: Option<&matrix_sdk::ruma::events::media_preview_config::MediaPreviews>,
) -> MediaPreviewMode {
    use matrix_sdk::ruma::events::media_preview_config::MediaPreviews;

    match previews {
        Some(MediaPreviews::Off) => MediaPreviewMode::Off,
        Some(MediaPreviews::Private) => MediaPreviewMode::Private,
        _ => MediaPreviewMode::On,
    }
}

/// Reads the OpenGraph object behind `GET /_matrix/client/v1/media/preview_url`;
/// `None` when the reply holds nothing worth a card.
fn parse_link_preview(url: &str, data: &str) -> Option<LinkPreview> {
    let value: serde_json::Value = serde_json::from_str(data).ok()?;
    let obj = value.as_object()?;

    let text = |key: &str| -> Option<String> {
        obj.get(key)
            .and_then(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned)
    };
    // OpenGraph spells sizes as strings, the spec's example spells them as numbers.
    let number = |key: &str| -> Option<u64> {
        let raw = obj.get(key)?;
        let n = raw
            .as_u64()
            .or_else(|| raw.as_str().and_then(|s| s.parse().ok()))?;
        (n > 0).then_some(n)
    };

    let host_of = |raw: &str| {
        matrix_sdk::reqwest::Url::parse(raw)
            .ok()
            .and_then(|u| u.host_str().map(str::to_owned))
    };

    fn same_text(a: Option<&str>, b: Option<&str>) -> bool {
        a.zip(b).is_some_and(|(x, y)| x.eq_ignore_ascii_case(y))
    }

    let mut title = text("og:title");
    let mut description = text("og:description");
    let site_name = text("og:site_name");
    let og_url = text("og:url");
    let image_mxc_uri = text("og:image").filter(|mxc| mxc.starts_with("mxc://"));

    let site_name = site_name
        .or_else(|| og_url.as_deref().and_then(|raw| host_of(raw)))
        .or_else(|| host_of(url));

    // Homeservers answer with the URL itself when a page has no title of its own.
    if same_text(title.as_deref(), Some(url)) {
        title = None;
    }
    if same_text(title.as_deref(), site_name.as_deref()) {
        title = None;
    }
    if same_text(description.as_deref(), site_name.as_deref()) {
        description = None;
    }

    if title.is_none() && description.is_none() && image_mxc_uri.is_none() {
        return None;
    }

    if title.is_none() {
        title = description.take();
    }

    Some(LinkPreview {
        url: url.to_owned(),
        title,
        description,
        site_name,
        image_mxc_uri,
        image_mime_type: text("og:image:type"),
        image_alt: text("og:image:alt"),
        image_width: number("og:image:width").and_then(|n| u32::try_from(n).ok()),
        image_height: number("og:image:height").and_then(|n| u32::try_from(n).ok()),
        image_size_bytes: number("matrix:image:size"),
    })
}

fn uiaa_can_finish_with_password(
    uiaa: &matrix_sdk::ruma::api::client::uiaa::UiaaInfo,
) -> bool {
    use matrix_sdk::ruma::api::client::uiaa::AuthType;

    uiaa.flows
        .iter()
        .any(|flow| {
            let mut pending = flow.stages.iter().filter(|stage| !uiaa.completed.contains(stage));
            matches!(pending.next(), Some(AuthType::Password)) && pending.next().is_none()
        })
}

fn change_password_outcome(err: &matrix_sdk::HttpError) -> ChangePasswordOutcome {
    use matrix_sdk::ruma::api::error::{ErrorBody, ErrorKind};

    if let Some(uiaa) = err.as_uiaa_response() {
        let kind = match uiaa.auth_error.as_deref().map(|body| &body.kind) {
            Some(ErrorKind::Forbidden) => ChangePasswordKind::WrongPassword,
            Some(ErrorKind::WeakPassword) => ChangePasswordKind::Rejected,
            Some(_) => ChangePasswordKind::Failed,
            None if uiaa_can_finish_with_password(uiaa) => ChangePasswordKind::WrongPassword,
            None => ChangePasswordKind::Unsupported,
        };
        return ChangePasswordOutcome {
            kind,
            message: uiaa.auth_error.as_deref().map(|body| body.message.clone()),
        };
    }

    let Some(api_error) = err.as_client_api_error() else {
        return ChangePasswordOutcome {
            kind: ChangePasswordKind::Failed,
            message: Some(err.to_string()),
        };
    };

    let ErrorBody::Standard(body) = &api_error.body else {
        return ChangePasswordOutcome {
            kind: ChangePasswordKind::Failed,
            message: Some(err.to_string()),
        };
    };

    let kind = match body.kind {
        ErrorKind::Forbidden => ChangePasswordKind::WrongPassword,
        ErrorKind::WeakPassword => ChangePasswordKind::Rejected,
        ErrorKind::Unrecognized if api_error.status_code.as_u16() == 404 => {
            ChangePasswordKind::Unsupported
        }
        _ => ChangePasswordKind::Failed,
    };

    ChangePasswordOutcome {
        kind,
        message: Some(body.message.clone()),
    }
}

/// Surfaces `M_INVITE_BLOCKED` (MSC4380) as a typed error so callers can explain the
/// rejection instead of showing a raw server message.
fn map_invite_result(result: Result<(), matrix_sdk::Error>) -> Result<(), FfiError> {
    use matrix_sdk::ruma::api::error::ErrorKind;

    result.map_err(|e| {
        if matches!(e.client_api_error_kind(), Some(ErrorKind::InviteBlocked)) {
            FfiError::InviteBlocked
        } else {
            FfiError::from(e)
        }
    })
}

pub(crate) fn call_member_min_level(
    levels: &matrix_sdk::ruma::events::room::power_levels::RoomPowerLevels,
) -> i64 {
    use matrix_sdk::ruma::events::TimelineEventType;
    let state_default: i64 = levels.state_default.into();
    levels
        .events
        .get(&TimelineEventType::from("org.matrix.msc3401.call.member"))
        .map(|&l| l.into())
        .unwrap_or(state_default)
}

pub(crate) fn map_power_levels(
    levels: &matrix_sdk::ruma::events::room::power_levels::RoomPowerLevels,
) -> RoomPowerLevels {
    let users: HashMap<String, i64> = levels
        .users
        .iter()
        .map(|(uid, l)| (uid.to_string(), ui_power_level((*l).into())))
        .collect();
    let events: HashMap<String, i64> = levels
        .events
        .iter()
        .map(|(t, l)| (t.to_string(), ui_power_level((*l).into())))
        .collect();
    let state_default: i64 = ui_power_level(levels.state_default.into());

    fn el(
        levels: &matrix_sdk::ruma::events::room::power_levels::RoomPowerLevels,
        t: &str,
        default: i64,
    ) -> i64 {
        use matrix_sdk::ruma::events::TimelineEventType;
        levels
            .events
            .get(&TimelineEventType::from(t))
            .map(|&l| ui_power_level(l.into()))
            .unwrap_or(default)
    }

    RoomPowerLevels {
        users,
        users_default: ui_power_level(levels.users_default.into()),
        events,
        events_default: ui_power_level(levels.events_default.into()),
        state_default,
        ban: ui_power_level(levels.ban.into()),
        kick: ui_power_level(levels.kick.into()),
        redact: ui_power_level(levels.redact.into()),
        invite: ui_power_level(levels.invite.into()),
        room_name: el(levels, "m.room.name", state_default),
        room_avatar: el(levels, "m.room.avatar", state_default),
        room_topic: el(levels, "m.room.topic", state_default),
        room_canonical_alias: el(levels, "m.room.canonical_alias", state_default),
        room_history_visibility: el(levels, "m.room.history_visibility", state_default),
        room_join_rules: el(levels, "m.room.join_rules", state_default),
        room_power_levels: el(levels, "m.room.power_levels", state_default),
        notifications_room: ui_power_level(levels.notifications.room.into()),
        space_child: el(levels, "m.space.child", state_default),
        beacon: el(levels, "m.room.beacon", state_default),
        beacon_info: el(levels, "m.room.beacon_info", state_default),
    }
}

/// [`map_power_levels`] with the room's creators folded into `users`.
///
/// Room version 12+ keeps creators out of the `users` map (they hold infinite power), so a plain
/// read of that map reports 0 for the creator and UIs built on it call the room owner a member.
pub(crate) fn map_room_power_levels(
    room: &matrix_sdk::Room,
    levels: &matrix_sdk::ruma::events::room::power_levels::RoomPowerLevels,
) -> RoomPowerLevels {
    let mut mapped = map_power_levels(levels);
    for creator in room.creators().into_iter().flatten() {
        let level: i64 = match levels.for_user(&creator) {
            UserPowerLevel::Infinite => INFINITE_POWER_LEVEL,
            UserPowerLevel::Int(v) => ui_power_level(v.into()),
            _ => continue,
        };
        let entry = mapped.users.entry(creator.to_string()).or_insert(0);
        *entry = (*entry).max(level);
    }
    mapped
}

type ThreadTimelineKey = (OwnedRoomId, OwnedEventId);

#[derive(Clone)]
pub struct TimelineManager {
    pub(crate) client: SdkClient,
    timelines: Arc<Mutex<HashMap<OwnedRoomId, Arc<Timeline>>>>,
    thread_timelines: Arc<Mutex<HashMap<ThreadTimelineKey, Arc<Timeline>>>>,
    thread_timeline_counts: Arc<Mutex<HashMap<ThreadTimelineKey, usize>>>,
    members_fetched: Arc<Mutex<HashSet<OwnedRoomId>>>,
}

impl TimelineManager {
    pub fn new(client: SdkClient) -> Self {
        Self {
            client,
            timelines: Arc::new(Mutex::new(HashMap::new())),
            thread_timelines: Arc::new(Mutex::new(HashMap::new())),
            thread_timeline_counts: Arc::new(Mutex::new(HashMap::new())),
            members_fetched: Arc::new(Mutex::new(HashSet::new())),
        }
    }

    pub fn clear(&self) {
        self.timelines
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        self.thread_timelines
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        self.thread_timeline_counts
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
        self.members_fetched
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clear();
    }

    fn cached_timeline(&self, room_id: &OwnedRoomId) -> Option<Arc<Timeline>> {
        self.timelines
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(room_id)
            .cloned()
    }

    pub async fn timeline_for(&self, room_id: &OwnedRoomId) -> Option<Arc<Timeline>> {
        let tl = match self.cached_timeline(room_id) {
            Some(tl) => tl,
            None => {
                let room = self.client.get_room(room_id)?;
                let built = Arc::new(
                    room.timeline_builder()
                        .with_focus(TimelineFocus::Live {
                            hide_threaded_events: true,
                        })
                        .event_filter(timeline_event_filter)
                        .track_read_marker_and_receipts(
                            TimelineReadReceiptTracking::MessageLikeEvents,
                        )
                        .build()
                        .await
                        .ok()?,
                );
                let mut map = self.timelines.lock().unwrap_or_else(|e| e.into_inner());
                map.entry(room_id.clone()).or_insert_with(|| built).clone()
            }
        };

        self.ensure_members_fetched(room_id, &tl);
        Some(tl)
    }

    pub async fn thread_timeline_for(
        &self,
        room_id: &OwnedRoomId,
        root_event_id: &OwnedEventId,
    ) -> Option<Arc<Timeline>> {
        let key = (room_id.clone(), root_event_id.clone());
        let cached = self
            .thread_timelines
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&key)
            .cloned();

        let tl = match cached {
            Some(tl) => tl,
            None => {
                let room = self.client.get_room(room_id)?;
                let built = Arc::new(
                    room.timeline_builder()
                        .with_focus(TimelineFocus::Thread {
                            thread_id: root_event_id.clone(),
                        })
                        .event_filter(timeline_event_filter)
                        .track_read_marker_and_receipts(
                            TimelineReadReceiptTracking::MessageLikeEvents,
                        )
                        .build()
                        .await
                        .ok()?,
                );
                let mut map = self
                    .thread_timelines
                    .lock()
                    .unwrap_or_else(|e| e.into_inner());
                map.entry(key).or_insert_with(|| built).clone()
            }
        };

        self.ensure_members_fetched(room_id, &tl);
        Some(tl)
    }

    pub fn retain_thread_timeline(
        &self,
        room_id: &OwnedRoomId,
        root_event_id: &OwnedEventId,
    ) {
        *self
            .thread_timeline_counts
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .entry((room_id.clone(), root_event_id.clone()))
            .or_insert(0) += 1;
    }

    pub fn release_thread_timeline(
        &self,
        room_id: &OwnedRoomId,
        root_event_id: &OwnedEventId,
    ) {
        let key = (room_id.clone(), root_event_id.clone());
        let remove = {
            let mut counts = self
                .thread_timeline_counts
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            let Some(count) = counts.get_mut(&key) else {
                return;
            };
            *count = count.saturating_sub(1);
            if *count == 0 {
                counts.remove(&key);
                true
            } else {
                false
            }
        };
        if remove {
            self.thread_timelines
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .remove(&key);
        }
    }

    fn ensure_members_fetched(&self, room_id: &OwnedRoomId, tl: &Arc<Timeline>) {
        let should_fetch = {
            let mut s = self
                .members_fetched
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            if s.contains(room_id) {
                false
            } else {
                s.insert(room_id.clone());
                true
            }
        };
        if should_fetch {
            let tlc = tl.clone();
            spawn_detached_core!(async move {
                let _ = tlc.fetch_members().await;
            });
        }
    }
}

pub struct CoreClient {
    pub sdk: SdkClient,
    pub timeline_mgr: TimelineManager,
    pub sync_service: Arc<Mutex<Option<Arc<SyncService>>>>,
    pub space_service: Arc<SpaceService>,
}

async fn room_topic_html(room: &Room) -> Option<String> {
    let raw = room
        .get_state_event_static::<RoomTopicEventContent>()
        .await
        .ok()
        .flatten()?;
    let state = raw.deserialize().ok()?;
    state
        .as_sync()?
        .as_original()?
        .content
        .topic_block
        .text
        .find_html()
        .filter(|html| !html.trim().is_empty())
        .map(ToOwned::to_owned)
}

fn ffi_notification_mode(mode: RoomNotificationMode) -> FfiRoomNotificationMode {
    match mode {
        RoomNotificationMode::AllMessages => FfiRoomNotificationMode::AllMessages,
        RoomNotificationMode::MentionsAndKeywordsOnly => {
            FfiRoomNotificationMode::MentionsAndKeywordsOnly
        }
        RoomNotificationMode::Mute => FfiRoomNotificationMode::Mute,
    }
}

async fn own_read_receipts(
    room: &Room,
    me: &UserId,
    threads: &[ReceiptThread],
) -> Vec<(OwnedEventId, Option<u64>)> {
    let mut receipts = Vec::new();
    for thread in threads {
        for receipt_type in [EventsReceiptType::Read, EventsReceiptType::ReadPrivate] {
            if let Ok(Some((event_id, receipt))) =
                room.load_user_receipt(receipt_type, thread, me).await
            {
                receipts.push((event_id, receipt.ts.map(|ts| ts.0.into())));
            }
        }
    }
    receipts
}

impl CoreClient {
    pub async fn new(sdk: SdkClient) -> Self {
        let timeline_mgr = TimelineManager::new(sdk.clone());
        let space_service = Arc::new(SpaceService::new(sdk.clone()).await);
        Self {
            sdk,
            timeline_mgr,
            sync_service: Arc::new(Mutex::new(None)),
            space_service,
        }
    }

    pub(crate) fn parse_rid(room_id: &str) -> Result<OwnedRoomId, FfiError> {
        OwnedRoomId::try_from(room_id).ffi()
    }

    pub(crate) fn parse_eid(event_id: &str) -> Result<OwnedEventId, FfiError> {
        OwnedEventId::try_from(event_id).ffi()
    }

    pub(crate) fn parse_via_servers(via: Vec<String>) -> Result<Vec<OwnedServerName>, FfiError> {
        via.into_iter()
            .map(|s| OwnedServerName::try_from(s.as_str()).ffi())
            .collect()
    }

    pub(crate) fn parse_uid(user_id: &str) -> Result<OwnedUserId, FfiError> {
        user_id.parse::<OwnedUserId>().ffi()
    }

    pub(crate) fn require_room(&self, room_id: &str) -> Result<Room, FfiError> {
        let rid = Self::parse_rid(room_id)?;
        self.sdk.get_room(&rid).or_ffi("room not found")
    }

    #[allow(dead_code)]
    pub(crate) async fn require_timeline(&self, room_id: &str) -> Result<Arc<Timeline>, FfiError> {
        self.timeline(room_id)
            .await
            .or_ffi("timeline not available")
    }

    pub fn user_id_str(&self) -> String {
        self.sdk
            .user_id()
            .map(|u| u.to_string())
            .unwrap_or_default()
    }

    pub fn whoami(&self) -> Option<String> {
        self.sdk.user_id().map(|u| u.to_string())
    }

    pub fn is_logged_in(&self) -> bool {
        self.sdk.user_id().is_some()
    }

    pub fn room(&self, room_id: &str) -> Option<Room> {
        OwnedRoomId::try_from(room_id)
            .ok()
            .and_then(|rid| self.sdk.get_room(&rid))
    }

    pub async fn timeline(&self, room_id: &str) -> Option<Arc<Timeline>> {
        let rid = OwnedRoomId::try_from(room_id).ok()?;
        self.timeline_mgr.timeline_for(&rid).await
    }

    pub async fn thread_timeline(
        &self,
        room_id: &str,
        root_event_id: &str,
    ) -> Option<Arc<Timeline>> {
        let rid = OwnedRoomId::try_from(room_id).ok()?;
        let root = OwnedEventId::try_from(root_event_id).ok()?;
        self.timeline_mgr.thread_timeline_for(&rid, &root).await
    }

    async fn event_timeline(
        &self,
        room_id: &str,
        event_id: &str,
        thread_root_event_id: Option<&str>,
    ) -> Option<Arc<Timeline>> {
        if let Some(root) = thread_root_event_id.filter(|root| !root.is_empty() && *root != event_id)
        {
            return self.thread_timeline(room_id, root).await;
        }
        self.timeline(room_id).await
    }

    /// Stickers and live location shares match none of the default push rules,
    /// so without these the homeserver never pushes them to this device.
    /// Notify for an event type that no default push rule matches, such as
    /// `m.sticker` or `m.beacon_info`. Push rules are account-scoped, so this is
    /// only called when the user asks for it, and turning it off deletes the
    /// rule again instead of leaving it behind.
    pub async fn set_event_notifications_enabled(
        &self,
        rule_id: String,
        event_type: String,
        enabled: bool,
    ) -> Result<(), FfiError> {
        use matrix_sdk::ruma::{
            api::client::push::{delete_pushrule, set_pushrule},
            push::{
                Action, EventMatchConditionData, NewConditionalPushRule, NewPushRule, PushCondition,
                RuleKind, SoundTweakValue, Tweak,
            },
        };

        let settings = self.sdk.notification_settings().await;
        let rule_exists = settings
            .ruleset()
            .await
            .get(RuleKind::Underride, &rule_id)
            .is_some();

        if enabled {
            if rule_exists {
                settings
                    .set_push_rule_enabled(RuleKind::Underride, &rule_id, true)
                    .await
                    .ffi()?;
            } else {
                let rule = NewPushRule::Underride(NewConditionalPushRule::new(
                    rule_id,
                    vec![PushCondition::EventMatch(EventMatchConditionData::new(
                        "type".into(),
                        event_type,
                    ))],
                    vec![
                        Action::Notify,
                        Action::SetTweak(Tweak::Sound(SoundTweakValue::Default)),
                    ],
                ));
                self.sdk
                    .send(set_pushrule::v3::Request::new(rule))
                    .await
                    .ffi()?;
            }
        } else if rule_exists {
            self.sdk
                .send(delete_pushrule::v3::Request::new(RuleKind::Underride, rule_id))
                .await
                .ffi()?;
        }

        Ok(())
    }

    pub async fn ensure_sync_service(&self) {
        if self
            .sync_service
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .is_some()
        {
            return;
        }
        if self.sdk.session_meta().is_none() {
            return;
        }
        let builder = SyncService::builder(self.sdk.clone()).with_offline_mode();
        match builder.build().await {
            Ok(svc) => {
                let mut g = self.sync_service.lock().unwrap_or_else(|e| e.into_inner());
                if g.is_none() {
                    g.replace(svc.into());
                }
            }
            Err(e) => warn!("ensure_sync_service: failed: {e:?}"),
        }
    }

    pub async fn ensure_sync_active(&self) {
        self.ensure_sync_service().await;
        let svc = {
            self.sync_service
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .as_ref()
                .cloned()
        };
        if let Some(svc) = svc {
            svc.start().await;
        }
        self.sdk.send_queue().set_enabled(true).await;
        let _ = self
            .sdk
            .send_queue()
            .respawn_tasks_for_rooms_with_unsent_requests()
            .await;
    }

    /// Subscribes the room in the room-list sliding sync so it receives full
    /// timeline updates instead of the limited 1-event list preview.
    pub async fn subscribe_room_full_timeline(&self, rid: &OwnedRoomId) {
        self.ensure_sync_service().await;
        let svc = {
            self.sync_service
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .as_ref()
                .cloned()
        };
        let Some(svc) = svc else {
            return;
        };
        let rls = svc.room_list_service();
        rls.set_room_subscriptions(&[rid.as_ref()]).await;
    }

    /// Same as [`Self::subscribe_room_full_timeline`], but waits until the
    /// sync service exists before subscribing.
    pub async fn subscribe_room_full_timeline_when_ready(&self, rid: &OwnedRoomId) {
        self.ensure_sync_service().await;
        let svc = loop {
            let s = {
                self.sync_service
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .as_ref()
                    .cloned()
            };
            if let Some(s) = s {
                break s;
            }
            matrix_sdk::sleep::sleep(Duration::from_millis(200)).await;
        };
        let rls = svc.room_list_service();
        rls.set_room_subscriptions(&[rid.as_ref()]).await;
    }

    /// Batch version of [`Self::subscribe_room_full_timeline`]: subscribes
    /// all given rooms in a single sliding-sync update so viewport prefetch
    /// (room list) and room-open re-assert don't each cost a sync round-trip.
    pub async fn subscribe_rooms_full_timeline(&self, rids: &[OwnedRoomId]) {
        if rids.is_empty() {
            return;
        }
        self.ensure_sync_service().await;
        let svc = {
            self.sync_service
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .as_ref()
                .cloned()
        };
        let Some(svc) = svc else {
            return;
        };
        let refs: Vec<&matrix_sdk::ruma::RoomId> = rids.iter().map(|r| r.as_ref()).collect();
        svc.room_list_service().set_room_subscriptions(&refs).await;
    }

    pub async fn login_password(
        &self,
        kind: PasswordLoginKind,
        identifier: String,
        password: String,
        country: Option<String>,
        device_display_name: Option<String>,
    ) -> Result<(), FfiError> {
        use matrix_sdk::ruma::api::client::uiaa::UserIdentifier;

        let identifier = identifier.trim().to_owned();
        if identifier.is_empty() {
            return Err(FfiError::Msg("identifier is required".into()));
        }

        let user_id = match kind {
            PasswordLoginKind::Username => {
                UserIdentifier::Matrix(MatrixUserIdentifier::new(identifier))
            }
            PasswordLoginKind::Email => UserIdentifier::Email(EmailUserIdentifier::new(identifier)),
            PasswordLoginKind::Phone => {
                let country = country.unwrap_or_default().trim().to_uppercase();
                if country.len() != 2 {
                    return Err(FfiError::Msg(
                        "phone login requires a 2-letter country code".into(),
                    ));
                }
                UserIdentifier::PhoneNumber(PhoneNumberUserIdentifier::new(country, identifier))
            }
        };

        let mut builder = self.sdk.matrix_auth().login_identifier(user_id, &password);

        if let Some(name) = device_display_name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            builder = builder.initial_device_display_name(name);
        }

        builder.send().await.map_err(FfiError::from)?;
        Ok(())
    }

    pub async fn finish_authenticated_setup_common(&self) {
        #[cfg(target_family = "wasm")]
        let _ = timeout_compat(
            Duration::from_secs(20),
            self.sdk.encryption().wait_for_e2ee_initialization_tasks(),
        )
        .await;
        #[cfg(not(target_family = "wasm"))]
        self.sdk
            .encryption()
            .wait_for_e2ee_initialization_tasks()
            .await;

        self.ensure_sync_service().await;

        self.sdk
            .send_queue()
            .respawn_tasks_for_rooms_with_unsent_requests()
            .await;

        let sdk = self.sdk.clone();
        crate::spawn_detached!(async move {
            for room in sdk.joined_rooms() {
                let _ = room.fetch_missing_global_profiles_in_background().await;
            }
            let _ = sdk.fetch_retention_configuration().await;
            #[cfg(not(target_family = "wasm"))]
            if let Some(cache) = sdk.event_cache() {
                cache
                    .run_search_backfill(matrix_sdk::event_cache::SearchBackfillStrategy::Foreground)
                    .await;
            }
        });
    }

    pub fn resolve_other_user(&self, other_user_id: Option<String>) -> Option<OwnedUserId> {
        other_user_id.and_then(|uid| uid.parse().ok())
    }

    pub async fn rooms(&self) -> Vec<RoomSummary> {
        let mut out = Vec::new();
        for r in self.sdk.joined_rooms() {
            let name = r
                .display_name()
                .await
                .map(|dn| dn.to_string())
                .unwrap_or_else(|_| r.room_id().to_string());
            out.push(RoomSummary {
                id: r.room_id().to_string(),
                name,
            });
        }
        out
    }

    pub async fn retry_by_txn(&self, room_id: String, txn_id: String) -> bool {
        if room_id.trim().is_empty() || txn_id.trim().is_empty() {
            return false;
        }

        self.sdk.send_queue().set_enabled(true).await;

        let Ok(rid) = OwnedRoomId::try_from(room_id.as_str()) else {
            return false;
        };
        if let Some(room) = self.sdk.get_room(&rid) {
            if let Ok((local_echoes, _)) = room.send_queue().subscribe().await {
                for local in local_echoes.iter().rev() {
                    if local.transaction_id.as_str() != txn_id {
                        continue;
                    }
                    if let matrix_sdk::send_queue::LocalEchoContent::Event { send_handle, .. } =
                        &local.content
                    {
                        if send_handle.unwedge().await.is_ok() {
                            return true;
                        }
                    }
                }
            }
        }

        let Some(tl) = self.timeline(&room_id).await else {
            return false;
        };

        for item in tl.items().await.iter().rev() {
            let Some(event) = item.as_event() else {
                continue;
            };
            if event.transaction_id().map(|id| id.as_str()) != Some(txn_id.as_str()) {
                continue;
            }
            if let Some(handle) = event.local_echo_send_handle() {
                return handle.unwedge().await.is_ok();
            }
        }

        false
    }

    pub async fn cancel_by_txn(&self, room_id: String, txn_id: String) -> bool {
        if room_id.trim().is_empty() || txn_id.trim().is_empty() {
            return false;
        }

        let Ok(rid) = OwnedRoomId::try_from(room_id.as_str()) else {
            return false;
        };
        let Some(room) = self.sdk.get_room(&rid) else {
            return false;
        };

        if let Ok((local_echoes, _)) = room.send_queue().subscribe().await {
            for local in local_echoes.iter().rev() {
                if local.transaction_id.as_str() != txn_id {
                    continue;
                }
                if let matrix_sdk::send_queue::LocalEchoContent::Event { send_handle, .. } =
                    &local.content
                {
                    if matches!(send_handle.abort().await, Ok(true)) {
                        return true;
                    }
                }
            }
        }

        // A failed send leaves the queue but stays as a local echo in the timeline,
        // and that one still has to be abortable.
        let Some(tl) = self.timeline(&room_id).await else {
            return false;
        };

        for item in tl.items().await.iter().rev() {
            let Some(event) = item.as_event() else {
                continue;
            };
            if event.transaction_id().map(|id| id.as_str()) != Some(txn_id.as_str()) {
                continue;
            }
            if let Some(handle) = event.local_echo_send_handle() {
                return matches!(handle.abort().await, Ok(true));
            }
        }

        false
    }

    pub async fn send_message(
        &self,
        room_id: String,
        body: String,
        formatted_body: Option<String>,
    ) -> Result<(), FfiError> {
        self.send_message_typed(room_id, body, formatted_body, MessageSendType::Text)
            .await
    }

    pub async fn send_message_typed(
        &self,
        room_id: String,
        body: String,
        formatted_body: Option<String>,
        send_type: MessageSendType,
    ) -> Result<(), FfiError> {
        self.ensure_sync_active().await;
        let tl = self
            .timeline(&room_id)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        let content = typed_content(&body, formatted_body.as_deref(), send_type);
        tl.send(content.into()).await.ffi().map(|_| ())
    }

    pub async fn event_at_timestamp(
        &self,
        room_id: String,
        ts_ms: i64,
        backward: bool,
    ) -> Result<Option<String>, FfiError> {
        use matrix_sdk::ruma::{
            MilliSecondsSinceUnixEpoch, RoomId, UInt,
            api::{Direction, client::room::get_event_by_timestamp},
        };

        let rid = RoomId::parse(&room_id).map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let dir = if backward { Direction::Backward } else { Direction::Forward };
        let ts = UInt::try_from(ts_ms.max(0) as u64)
            .map(MilliSecondsSinceUnixEpoch)
            .map_err(|_| FfiError::Msg("timestamp out of range".into()))?;
        let request = get_event_by_timestamp::v1::Request::new(rid.to_owned(), ts, dir);
        match self.sdk.send(request).await {
            Ok(response) => Ok(Some(response.event_id.to_string())),
            Err(error) if endpoint_unavailable(&error) => Ok(None),
            Err(error) => Err(FfiError::Msg(error.to_string())),
        }
    }

    pub async fn reply(
        &self,
        room_id: String,
        in_reply_to: String,
        body: String,
        formatted_body: Option<String>,
    ) -> Result<(), FfiError> {
        self.reply_typed(room_id, in_reply_to, body, formatted_body, MessageSendType::Text)
            .await
    }

    pub async fn reply_typed(
        &self,
        room_id: String,
        in_reply_to: String,
        body: String,
        formatted_body: Option<String>,
        send_type: MessageSendType,
    ) -> Result<(), FfiError> {
        self.ensure_sync_active().await;
        let tl = self
            .timeline(&room_id)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        let reply_to =
            EventId::parse(&in_reply_to).map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let content = typed_content_no_rel(&body, formatted_body.as_deref(), send_type);
        tl.send_reply(content, reply_to.to_owned())
            .await
            .ffi()
            .map(|_| ())
    }

    pub async fn edit(
        &self,
        room_id: String,
        target_event_id: String,
        new_body: String,
        formatted_body: Option<String>,
        is_emote: bool,
    ) -> Result<(), FfiError> {
        use matrix_sdk::room::edit::EditedContent;
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let eid = EventId::parse(&target_event_id)
            .map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let cleaned = cleaned_formatted_body(formatted_body.as_deref());
        let content = if is_emote {
            let mut emote = match cleaned.as_deref() {
                Some(html) => MsgNoRel::emote_html(&new_body, html),
                None => MsgNoRel::emote_plain(&new_body),
            };
            if let Some(mentions) = mentions_for(&new_body, formatted_body.as_deref()) {
                emote = emote.add_mentions(mentions);
            }
            emote
        } else {
            text_content_no_rel(&new_body, formatted_body.as_deref())
        };
        let edited = EditedContent::RoomMessage(content);
        let content = room.make_edit_event(&eid, edited).await.ffi()?;
        room.send_queue().send(content).await.ffi().map(|_| ())
    }

    pub async fn edit_caption(
        &self,
        room_id: String,
        target_event_id: String,
        caption: Option<String>,
        formatted_caption: Option<String>,
    ) -> Result<(), FfiError> {
        use matrix_sdk::room::edit::EditedContent;
        use matrix_sdk::ruma::events::room::message::FormattedBody;
        let tl = self
            .timeline(&room_id)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        let eid = EventId::parse(&target_event_id)
            .map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let item = tl
            .item_by_event_id(&eid)
            .await
            .ok_or_else(|| FfiError::Msg("event not found".into()))?;
        let mentions = mentions_for(
            caption.as_deref().unwrap_or(""),
            formatted_caption.as_deref(),
        );
        let cleaned_caption = cleaned_formatted_body(formatted_caption.as_deref());
        let edited = EditedContent::MediaCaption {
            caption,
            formatted_caption: cleaned_caption.map(FormattedBody::html),
            mentions,
        };
        tl.edit(&item.identifier(), edited).await.ffi()
    }

    pub async fn edit_poll(
        &self,
        room_id: String,
        poll_event_id: String,
        def: PollDefinition,
    ) -> Result<(), FfiError> {
        use matrix_sdk::room::edit::EditedContent;
        let tl = self
            .timeline(&room_id)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        let eid =
            EventId::parse(&poll_event_id).map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let item = tl
            .item_by_event_id(&eid)
            .await
            .ok_or_else(|| FfiError::Msg("event not found".into()))?;
        let block = crate::build_unstable_poll_content(&def)?;
        let edited = EditedContent::PollStart {
            fallback_text: def.question.clone(),
            new_content: block.poll_start,
        };
        tl.edit(&item.identifier(), edited).await.ffi()
    }

    pub async fn redact(
        &self,
        room_id: String,
        event_id: String,
        reason: Option<String>,
    ) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let eid =
            EventId::parse(&event_id).map_err(|_| FfiError::Msg("invalid event id".into()))?;
        if let Some(tl) = self.timeline(&room_id).await {
            if let Some(item) = tl.item_by_event_id(&eid).await {
                return tl.redact(&item.identifier(), reason.as_deref()).await.ffi();
            }
        }
        room.redact(&eid, reason.as_deref(), None)
            .await
            .ffi()
            .map(|_| ())
    }

    /// Toggles a reaction. [shortcode] is MSC4027's optional textual name, only
    /// meaningful when [emoji] is an mxc URI, and is sent under the unstable
    /// field name until the MSC merges.
    pub async fn react(
        &self,
        room_id: String,
        event_id: String,
        emoji: String,
        shortcode: Option<String>,
        thread_root_event_id: Option<String>,
    ) -> Result<(), FfiError> {
        let tl = self
            .event_timeline(&room_id, &event_id, thread_root_event_id.as_deref())
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        let eid =
            EventId::parse(&event_id).map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let (tl, item) = match tl.item_by_event_id(&eid).await {
            Some(item) => (tl, item),
            None => {
                let room = self
                    .room(&room_id)
                    .ok_or_else(|| FfiError::Msg("room not found".into()))?;
                let focused = room
                    .timeline_builder()
                    .with_focus(TimelineFocus::Event {
                        target: eid.clone(),
                        num_context_events: 0,
                        thread_mode: TimelineEventFocusThreadMode::Automatic {
                            hide_threaded_events: false,
                        },
                    })
                    .event_filter(timeline_event_filter)
                    .build()
                    .await
                    .ffi()?;
                let item = focused
                    .item_by_event_id(&eid)
                    .await
                    .ok_or_else(|| FfiError::Msg("event not found".into()))?;
                (Arc::new(focused), item)
            }
        };

        let extra = shortcode
            .filter(|_| emoji.starts_with("mxc://"))
            .filter(|s| !s.is_empty() && s.len() <= MSC4027_SHORTCODE_MAX_BYTES)
            .map(|shortcode| {
                let mut map = serde_json::Map::new();
                map.insert(
                    MSC4027_SHORTCODE_FIELD.to_owned(),
                    serde_json::Value::String(shortcode),
                );
                map
            });

        match extra {
            Some(extra) => tl
                .toggle_reaction_with_extra_content(&item.identifier(), &emoji, Some(extra))
                .await
                .ffi()
                .map(|_| ()),
            None => tl
                .toggle_reaction(&item.identifier(), &emoji)
                .await
                .ffi()
                .map(|_| ()),
        }
    }

    pub async fn send_thread_text(
        &self,
        room_id: String,
        root_event_id: String,
        body: String,
        reply_to_event_id: Option<String>,
        formatted_body: Option<String>,
    ) -> Result<(), FfiError> {
        self.send_thread_text_typed(
            room_id,
            root_event_id,
            body,
            reply_to_event_id,
            formatted_body,
            MessageSendType::Text,
        )
        .await
    }

    pub async fn send_thread_text_typed(
        &self,
        room_id: String,
        root_event_id: String,
        body: String,
        reply_to_event_id: Option<String>,
        formatted_body: Option<String>,
        send_type: MessageSendType,
    ) -> Result<(), FfiError> {
        let tl = self
            .thread_timeline(&room_id, &root_event_id)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        if let Some(reply_to) = reply_to_event_id {
            let reply_to = OwnedEventId::try_from(reply_to)
                .map_err(|_| FfiError::Msg("invalid event id".into()))?;
            tl.send_reply(
                typed_content_no_rel(&body, formatted_body.as_deref(), send_type),
                reply_to,
            )
            .await
            .ffi()
            .map(|_| ())
        } else {
            let content = typed_content(&body, formatted_body.as_deref(), send_type);
            tl.send(content.into()).await.ffi().map(|_| ())
        }
    }

    pub async fn mark_read(
        &self,
        room_id: String,
        send_public_receipt: bool,
    ) -> Result<(), FfiError> {
        self.mark_room_seen_latest(room_id, send_public_receipt).await.map(|_| ())
    }

    pub async fn mark_read_at(
        &self,
        room_id: String,
        event_id: String,
        send_public_receipt: bool,
    ) -> Result<(), FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let eid =
            EventId::parse(&event_id).map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let receipt_type = if send_public_receipt {
            ReceiptType::Read
        } else {
            ReceiptType::ReadPrivate
        };
        room.send_single_receipt(receipt_type, ReceiptThread::Unthreaded, eid.to_owned())
            .await
            .ffi()
    }

    pub async fn mark_thread_read_at(
        &self,
        room_id: String,
        thread_root_event_id: String,
        event_id: String,
        send_public_receipt: bool,
    ) -> Result<(), FfiError> {
        let tl = self
            .thread_timeline(&room_id, &thread_root_event_id)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        let eid =
            EventId::parse(&event_id).map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let receipt_type = if send_public_receipt {
            ReceiptType::Read
        } else {
            ReceiptType::ReadPrivate
        };
        tl.send_single_receipt(receipt_type, eid.to_owned())
            .await
            .ffi()
            .map(|_| ())
    }

    pub async fn mark_fully_read_at(
        &self,
        room_id: String,
        event_id: String,
        send_public_receipt: bool,
    ) -> Result<(), FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let eid = OwnedEventId::try_from(event_id.as_str())
            .map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let receipts = if send_public_receipt {
            matrix_sdk::room::Receipts::new()
                .public_read_receipt(eid.clone())
                .fully_read_marker(eid)
        } else {
            matrix_sdk::room::Receipts::new()
                .private_read_receipt(eid.clone())
                .fully_read_marker(eid)
        };
        room.send_multiple_receipts(receipts).await.ffi()?;
        let _ = room.set_unread_flag(false).await;
        Ok(())
    }

    pub async fn mark_room_seen_latest(
        &self,
        room_id: String,
        send_public_receipt: bool,
    ) -> Result<bool, FfiError> {
        let tl = self
            .timeline(&room_id)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;

        let receipt_type = if send_public_receipt {
            ReceiptType::Read
        } else {
            ReceiptType::ReadPrivate
        };
        let sent = tl.mark_as_read(receipt_type).await.ffi()?;
        tl.room().set_unread_flag(false).await.ffi()?;
        Ok(sent)
    }

    pub async fn set_mark_unread(&self, room_id: String, unread: bool) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        room.set_unread_flag(unread).await.ffi()
    }

    pub async fn is_marked_unread(&self, room_id: String) -> Result<Option<bool>, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        Ok(Some(room.is_marked_unread()))
    }

    pub async fn own_thread_last_read(&self, room_id: String, thread_id: String) -> OwnReceipt {
        let empty = OwnReceipt {
            event_id: None,
            ts_ms: None,
        };
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return empty;
        };
        let Ok(root) = OwnedEventId::try_from(thread_id) else {
            return empty;
        };
        let Some(room) = self.sdk.get_room(&rid) else {
            return empty;
        };
        let Some(me) = self.sdk.user_id() else {
            return empty;
        };
        let receipts = own_read_receipts(&room, me, &[ReceiptThread::Thread(root)]).await;
        match receipts
            .into_iter()
            .filter_map(|(event_id, ts)| Some((event_id, ts?)))
            .max_by_key(|(_, ts)| *ts)
        {
            Some((event_id, ts)) => OwnReceipt {
                event_id: Some(event_id.to_string()),
                ts_ms: Some(ts),
            },
            None => empty,
        }
    }

    pub async fn fully_read_event_id(&self, room_id: String) -> Option<String> {
        let tl = self.timeline(&room_id).await?;
        tl.fully_read_event_id().map(|event_id| event_id.to_string())
    }

    pub async fn own_last_read(&self, room_id: String) -> OwnReceipt {
        let empty = OwnReceipt {
            event_id: None,
            ts_ms: None,
        };
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return empty;
        };
        let Some(room) = self.sdk.get_room(&rid) else {
            return empty;
        };
        let Some(me) = self.sdk.user_id() else {
            return empty;
        };

        let receipts =
            own_read_receipts(&room, me, &[ReceiptThread::Unthreaded, ReceiptThread::Main]).await;
        let items = match self.timeline_mgr.cached_timeline(&rid) {
            Some(timeline) if !receipts.is_empty() => Some(timeline.items().await),
            _ => None,
        };
        let position = |event_id: &OwnedEventId| {
            items
                .as_ref()?
                .iter()
                .enumerate()
                .find_map(|(index, item)| {
                    let event = item.as_event()?;
                    (event.event_id() == Some(event_id.as_ref()))
                        .then(|| (index, u64::from(event.timestamp().0)))
                })
        };
        let mut in_timeline = None;
        let mut outside = None;
        for (event_id, ts) in receipts {
            if let Some((index, event_ts)) = position(&event_id) {
                if in_timeline
                    .as_ref()
                    .is_none_or(|(best_index, _, best_ts, _)| (index, ts) > (*best_index, *best_ts))
                {
                    in_timeline = Some((index, event_id, ts, event_ts));
                }
            } else if let Some(ts) = ts
                && outside.as_ref().is_none_or(|(_, best)| ts >= *best)
            {
                outside = Some((event_id, ts));
            }
        }
        let latest_receipt = match (in_timeline, outside) {
            (Some((_, _, Some(ts), _)), Some((event_id, outside_ts))) if outside_ts > ts => {
                Some((event_id, Some(outside_ts)))
            }
            (Some((_, event_id, ts, event_ts)), _) => Some((event_id, ts.or(Some(event_ts)))),
            (None, outside) => outside.map(|(event_id, ts)| (event_id, Some(ts))),
        };
        if let Some((event_id, ts_ms)) = latest_receipt {
            return OwnReceipt {
                event_id: Some(event_id.to_string()),
                ts_ms,
            };
        }

        if let Some(tl) = self.timeline_mgr.timeline_for(&rid).await
            && let Some((eid, receipt)) = tl.latest_user_read_receipt(me).await
        {
            return OwnReceipt {
                event_id: Some(eid.to_string()),
                ts_ms: receipt.ts.map(|t| t.0.into()),
            };
        }

        let Some(latest) = room.read_receipts().latest_active else {
            return empty;
        };
        let ts_ms = room
            .load_or_fetch_event(&latest.event_id, None)
            .await
            .ok()
            .and_then(|event| event.timestamp())
            .map(|ts| ts.0.into());
        OwnReceipt {
            event_id: Some(latest.event_id.to_string()),
            ts_ms,
        }
    }

    pub async fn is_event_read_by(
        &self,
        room_id: String,
        event_id: String,
        user_id: String,
    ) -> Result<(), FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let eid =
            EventId::parse(&event_id).map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let uid = user_id
            .parse::<OwnedUserId>()
            .map_err(|_| FfiError::Msg("invalid user id".into()))?;
        let tl = self
            .timeline_mgr
            .timeline_for(&rid)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        let latest = tl
            .latest_user_read_receipt_timeline_event_id(&uid)
            .await
            .ok_or_else(|| FfiError::Msg("no read receipt found".into()))?;
        let items = tl.items().await;
        let mut idx_latest = None;
        let mut idx_mine = None;
        for (i, it) in items.iter().enumerate() {
            if let Some(ev) = it.as_event() {
                if let Some(e) = ev.event_id() {
                    if e == &latest {
                        idx_latest = Some(i);
                    }
                    if e == &eid {
                        idx_mine = Some(i);
                    }
                }
            }
            if idx_latest.is_some() && idx_mine.is_some() {
                break;
            }
        }
        if matches!((idx_mine, idx_latest), (Some(i_m), Some(i_l)) if i_l >= i_m) {
            Ok(())
        } else {
            Err(FfiError::Msg("event not read by user".into()))
        }
    }

    pub async fn paginate_backwards(&self, room_id: String, count: u16) -> Result<bool, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let tl = self
            .timeline_mgr
            .timeline_for(&rid)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        let me = self.user_id_str();
        Ok(paginate_backwards_visible(&tl, &rid, &me, count as usize).await)
    }

    pub async fn paginate_forwards(&self, room_id: String, count: u16) -> Result<bool, FfiError> {
        let tl = self
            .timeline(&room_id)
            .await
            .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;
        tl.paginate_forwards(count).await.ffi()
    }

    pub async fn event_details(
        &self,
        room_id: String,
        event_id: String,
    ) -> Result<Option<MessageEvent>, FfiError> {
        let rid =
            OwnedRoomId::try_from(room_id).map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let eid = OwnedEventId::try_from(event_id)
            .map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let tl = room
            .timeline_builder()
            .event_filter(timeline_event_filter)
            .with_focus(TimelineFocus::Event {
                target: eid,
                num_context_events: 0,
                thread_mode: TimelineEventFocusThreadMode::Automatic {
                    hide_threaded_events: false,
                },
            })
            .build()
            .await
            .ffi()?;
        let me = self.user_id_str();
        let (items, _) = tl.subscribe().await;
        Ok(items
            .iter()
            .rev()
            .filter_map(|it| {
                it.as_event().and_then(|ev| {
                    map_timeline_event(ev, rid.as_str(), Some(&it.unique_id().0.to_string()), &me)
                })
            })
            .find(|ev| {
                !ev.body.trim().is_empty() || ev.attachment.is_some() || ev.sticker.is_some()
            }))
    }

    pub async fn forward_event(
        &self,
        source_room_id: String,
        event_id: String,
        target_room_ids: Vec<String>,
    ) -> Result<ForwardResult, FfiError> {
        let rid = OwnedRoomId::try_from(source_room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid source room id".into()))?;
        let eid = OwnedEventId::try_from(event_id.as_str())
            .map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let source = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("source room not found".into()))?;

        let event = source.load_or_fetch_event(&eid, None).await.ffi()?;
        let raw = event.into_raw();
        let json: serde_json::Value = serde_json::from_str(raw.json().get())
            .map_err(|e| FfiError::Msg(format!("event is not valid json: {e}")))?;
        let serde_json::Value::Object(root) = json else {
            return Err(FfiError::Msg("event is not a json object".into()));
        };
        let event_type = root
            .get("type")
            .and_then(|v| v.as_str())
            .ok_or_else(|| FfiError::Msg("event has no type".into()))?
            .to_string();
        if event_type != "m.room.message" && event_type != "m.sticker" {
            return Err(FfiError::Msg(format!("cannot forward {event_type}")));
        }
        let serde_json::Value::Object(mut content) = root
            .get("content")
            .cloned()
            .ok_or_else(|| FfiError::Msg("event has no content".into()))?
        else {
            return Err(FfiError::Msg("event content is not an object".into()));
        };
        content.remove("m.relates_to");
        content.remove("m.in_reply_to");
        let content = serde_json::Value::Object(content);

        let mut sent = Vec::new();
        let mut failed = Vec::new();
        for target_room_id in target_room_ids {
            let target = OwnedRoomId::try_from(target_room_id.as_str())
                .ok()
                .and_then(|id| self.sdk.get_room(&id));
            let Some(target) = target else {
                failed.push(target_room_id);
                continue;
            };
            match target.send_raw(&event_type, content.clone()).await {
                Ok(_) => sent.push(target_room_id),
                Err(_) => failed.push(target_room_id),
            }
        }
        Ok(ForwardResult { sent, failed })
    }

    pub async fn recent_events(&self, room_id: String, limit: u32) -> Vec<MessageEvent> {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return vec![];
        };
        let Some(tl) = self.timeline_mgr.timeline_for(&rid).await else {
            return vec![];
        };
        let me = self.user_id_str();
        let (items, _) = tl.subscribe().await;
        let mut out: Vec<MessageEvent> = items
            .iter()
            .rev()
            .filter_map(|it| {
                it.as_event().and_then(|ev| {
                    map_timeline_event(ev, rid.as_str(), Some(&it.unique_id().0.to_string()), &me)
                })
            })
            .take(limit as usize)
            .collect();

        out.reverse();
        out
    }

    pub async fn events_by_ids(
        &self,
        room_id: String,
        event_ids: Vec<String>,
    ) -> Vec<MessageEvent> {
        let Ok(rid) = OwnedRoomId::try_from(room_id.as_str()) else {
            return vec![];
        };
        let me = self.user_id_str();
        let mut slots: Vec<Option<MessageEvent>> = vec![None; event_ids.len()];

        if let Some(tl) = self.timeline_mgr.timeline_for(&rid).await {
            let items = tl.items().await;
            for (index, raw) in event_ids.iter().enumerate() {
                let Ok(eid) = OwnedEventId::try_from(raw.as_str()) else {
                    continue;
                };
                if let Some(item) = items
                    .iter()
                    .find(|item| item.as_event().and_then(|ev| ev.event_id()) == Some(eid.as_ref()))
                {
                    slots[index] = map_timeline_item(item, &rid, &tl, &me);
                }
            }
        }

        let mut thread_roots: HashMap<OwnedEventId, Vec<usize>> = HashMap::new();
        for (index, raw) in event_ids.iter().enumerate() {
            if slots[index].is_some() {
                continue;
            }
            let Ok(eid) = OwnedEventId::try_from(raw.as_str()) else {
                continue;
            };
            let Some(cache) = self.sdk.event_cache() else {
                continue;
            };
            let Ok((cache, _)) = cache.room(&rid).await else {
                continue;
            };
            let Ok(Some(event)) = cache.find_event(&eid).await else {
                continue;
            };
            if let Some(root) = matrix_sdk_base::serde_helpers::extract_thread_root(event.raw()) {
                thread_roots.entry(root).or_default().push(index);
            }
        }

        for (root, indices) in thread_roots {
            let Some(tl) = self.thread_timeline(rid.as_str(), root.as_str()).await else {
                continue;
            };
            let items = tl.items().await;
            for index in indices {
                let Ok(eid) = OwnedEventId::try_from(event_ids[index].as_str()) else {
                    continue;
                };
                if let Some(item) = items
                    .iter()
                    .find(|item| item.as_event().and_then(|ev| ev.event_id()) == Some(eid.as_ref()))
                {
                    slots[index] = map_timeline_item(item, &rid, &tl, &me);
                }
            }
        }

        for (index, raw) in event_ids.iter().enumerate() {
            if slots[index].is_some() {
                continue;
            }
            slots[index] = self
                .event_details(rid.to_string(), raw.clone())
                .await
                .ok()
                .flatten();
        }

        slots.into_iter().flatten().collect()
    }

    pub async fn set_typing(&self, room_id: String, typing: bool) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        room.typing_notice(typing).await.ffi()
    }

    async fn build_room_profile(&self, room: &Room) -> Result<RoomProfile, FfiError> {
        let rid = room.room_id();
        let name = room
            .display_name()
            .await
            .map(|d| d.to_string())
            .unwrap_or_else(|_| rid.to_string());
        let topic = room.topic();
        let topic_html = room_topic_html(room).await;
        let member_count = human_member_count(room, room.joined_members_count());
        let is_encrypted = matches!(room.encryption_state(), EncryptionState::Encrypted);
        let is_dm = room.is_dm();
        let is_public = room.is_public() == Some(true);
        let mut avatar_url = room.avatar_url().map(|m| m.to_string());
        let canonical_alias = room.canonical_alias().map(|a| a.to_string());
        let alt_aliases = room.alt_aliases().iter().map(|a| a.to_string()).collect();
        let room_version = room.version().map(|v| v.to_string());

        if avatar_url.is_none() && is_dm {
            if let Some(me) = self.sdk.user_id() {
                let members = timeout_compat(
                    Duration::from_secs(10),
                    room.members(RoomMemberships::ACTIVE),
                )
                .await
                .ok()
                .and_then(Result::ok)
                .unwrap_or_default();
                if let Some(peer) = members.into_iter().find(|m| m.user_id() != me) {
                    avatar_url = peer.avatar_url().map(|mxc| mxc.to_string());
                }
            }
        }

        Ok(RoomProfile {
            room_id: rid.to_string(),
            name,
            topic,
            topic_html,
            member_count,
            is_encrypted,
            is_dm,
            is_public,
            avatar_url,
            canonical_alias,
            alt_aliases,
            room_version,
        })
    }

    pub async fn room_profile(&self, room_id: String) -> Result<Option<RoomProfile>, FfiError> {
        let rid = Self::parse_rid(&room_id)?;
        let room = self.sdk.get_room(&rid).or_ffi("room not found")?;
        Ok(Some(self.build_room_profile(&room).await?))
    }

    async fn resolve_room_action_state_impl(
        &self,
        room: &Room,
    ) -> Result<RoomActionState, FfiError> {
        let me = self.sdk.user_id();

        let power_levels = room.power_levels_or_default().await;
        let my_level: i64 = match me.as_ref() {
            Some(uid) => effective_user_level(room, &power_levels, uid.as_ref()),
            None => 0,
        };

        let events_default: i64 = power_levels.events_default.into();
        let state_default: i64 = power_levels.state_default.into();

        let send_message = {
            let min_level = power_levels
                .events
                .get(&matrix_sdk::ruma::events::TimelineEventType::RoomMessage)
                .copied()
                .map(|v| v.into())
                .unwrap_or(events_default);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to send messages")
            }
        };

        let send_reaction = {
            let min_level = power_levels
                .events
                .get(&matrix_sdk::ruma::events::TimelineEventType::Reaction)
                .copied()
                .map(|v| v.into())
                .unwrap_or(events_default);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to react")
            }
        };

        let edit_name = {
            let min_level: i64 = power_levels
                .events
                .get(&matrix_sdk::ruma::events::TimelineEventType::RoomName)
                .copied()
                .map(|v| v.into())
                .unwrap_or(state_default);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to edit room name")
            }
        };

        let edit_topic = {
            let min_level: i64 = power_levels
                .events
                .get(&matrix_sdk::ruma::events::TimelineEventType::RoomTopic)
                .copied()
                .map(|v| v.into())
                .unwrap_or(state_default);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to edit room topic")
            }
        };

        let edit_avatar = {
            let min_level: i64 = power_levels
                .events
                .get(&matrix_sdk::ruma::events::TimelineEventType::RoomAvatar)
                .copied()
                .map(|v| v.into())
                .unwrap_or(state_default);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to change the room avatar")
            }
        };

        let invite = {
            let min_level: i64 = power_levels.invite.into();
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to invite users")
            }
        };

        let manage_settings = {
            if my_level >= 100 {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to manage room settings")
            }
        };

        // Linking a room into a space is an m.space.child state event, so it follows that
        // event's power level (state_default unless the room overrides it).
        let space_child = {
            let min_level: i64 = power_levels
                .events
                .get(&matrix_sdk::ruma::events::TimelineEventType::from(
                    "m.space.child",
                ))
                .copied()
                .map(|v| v.into())
                .unwrap_or(state_default);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to add rooms to this space")
            }
        };

        let redact_others = {
            let min_level: i64 = power_levels.redact.into();
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to redact others' messages")
            }
        };

        let pin = {
            let min_level = power_levels
                .events
                .get(&matrix_sdk::ruma::events::TimelineEventType::RoomPinnedEvents)
                .copied()
                .map(|v| v.into())
                .unwrap_or(state_default);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to pin messages")
            }
        };

        let voice_call = {
            let min_level = call_member_min_level(&power_levels);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to start calls")
            }
        };

        let video_call = {
            let min_level = call_member_min_level(&power_levels);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to start calls")
            }
        };

        Ok(RoomActionState {
            room_id: room.room_id().to_string(),
            voice_call,
            video_call,
            send_message,
            send_reaction,
            edit_name,
            edit_topic,
            edit_avatar,
            invite,
            manage_settings,
            space_child,
            redact_others,
            pin,
        })
    }

    async fn resolve_member_action_state_impl(
        &self,
        room: &Room,
        user_id: &str,
    ) -> Result<MemberActionState, FfiError> {
        let me = self
            .sdk
            .user_id()
            .ok_or_else(|| FfiError::Msg("not logged in".into()))?;

        let is_dm = room.is_dm();

        let power_levels = room.power_levels_or_default().await;
        let my_level: i64 = effective_user_level(room, &power_levels, me.as_ref());

        let target_user_id = matrix_sdk::ruma::OwnedUserId::try_from(&*user_id)
            .map_err(|_| FfiError::Msg("invalid target user id".into()))?;
        let target_level: i64 = effective_user_level(room, &power_levels, target_user_id.as_ref());

        let direct_message = if me.as_str() == user_id {
            ActionAvailability::disabled("You cannot start a direct message with yourself.")
        } else if is_dm {
            ActionAvailability::enabled()
        } else {
            let members = room.members(RoomMemberships::ACTIVE).await.ffi()?;
            let is_active_member = members
                .into_iter()
                .any(|member| member.user_id().as_str() == user_id);

            if is_active_member {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled(
                    "You can only start a direct message with an active room member.",
                )
            }
        };

        let (kick, ban, unban) = if is_dm {
            (
                ActionAvailability::hidden(),
                ActionAvailability::hidden(),
                ActionAvailability::hidden(),
            )
        } else {
            let min_kick_level: i64 = power_levels.kick.into();
            let min_ban_level: i64 = power_levels.ban.into();

            // Look up target membership
            let target_member = room
                .get_member(
                    <&matrix_sdk::ruma::UserId>::try_from(user_id)
                        .map_err(|_| FfiError::Msg("invalid user id".into()))?,
                )
                .await
                .ffi()?;

            let is_banned = target_member
                .as_ref()
                .map(|m| {
                    m.membership() == &matrix_sdk::ruma::events::room::member::MembershipState::Ban
                })
                .unwrap_or(false);

            if is_banned {
                // Target is banned: only unban is relevant
                let unban = if my_level < min_ban_level {
                    ActionAvailability::disabled("You don't have permission to unban users")
                } else if my_level <= target_level {
                    ActionAvailability::disabled(
                        "You cannot unban users with equal or higher power level",
                    )
                } else {
                    ActionAvailability::enabled()
                };
                (
                    ActionAvailability::hidden(),
                    ActionAvailability::hidden(),
                    unban,
                )
            } else {
                // Target is not banned: kick and ban are relevant
                let kick = if me.as_str() == user_id {
                    ActionAvailability::disabled("You cannot kick yourself")
                } else if my_level < min_kick_level {
                    ActionAvailability::disabled("You don't have permission to kick users")
                } else if my_level <= target_level {
                    ActionAvailability::disabled(
                        "You cannot kick users with equal or higher power level",
                    )
                } else {
                    ActionAvailability::enabled()
                };

                let ban = if me.as_str() == user_id {
                    ActionAvailability::disabled("You cannot ban yourself")
                } else if my_level < min_ban_level {
                    ActionAvailability::disabled("You don't have permission to ban users")
                } else if my_level <= target_level {
                    ActionAvailability::disabled(
                        "You cannot ban users with equal or higher power level",
                    )
                } else {
                    ActionAvailability::enabled()
                };

                (kick, ban, ActionAvailability::hidden())
            }
        };

        Ok(MemberActionState {
            room_id: room.room_id().to_string(),
            user_id: user_id.to_owned(),
            direct_message,
            kick,
            ban,
            unban,
        })
    }

    pub async fn room_action_state(&self, room_id: String) -> Result<RoomActionState, FfiError> {
        let room = self.require_room(&room_id)?;
        self.resolve_room_action_state_impl(&room).await
    }

    pub async fn member_action_state(
        &self,
        room_id: String,
        user_id: String,
    ) -> Result<MemberActionState, FfiError> {
        let room = self.require_room(&room_id)?;
        self.resolve_member_action_state_impl(&room, &user_id).await
    }

    pub async fn ensure_dm_if_allowed(
        &self,
        room_id: String,
        user_id: String,
    ) -> Result<String, FfiError> {
        let room = self.require_room(&room_id)?;
        let action_state = self
            .resolve_member_action_state_impl(&room, &user_id)
            .await?;

        if !matches!(
            action_state.direct_message.presentation,
            ActionPresentation::Enabled
        ) {
            return Err(FfiError::Msg(
                action_state
                    .direct_message
                    .reason
                    .unwrap_or_else(|| "You cannot start a direct message with this user.".into()),
            ));
        }

        self.ensure_dm(user_id).await
    }

    async fn resolve_message_action_state_impl(
        &self,
        room: &Room,
        event_id: &str,
        sender_user_id: &str,
    ) -> Result<MessageActionState, FfiError> {
        let me = self
            .sdk
            .user_id()
            .ok_or_else(|| FfiError::Msg("not logged in".into()))?;

        let power_levels = room.power_levels_or_default().await;
        let my_level: i64 = effective_user_level(room, &power_levels, me.as_ref());

        let sender_id = matrix_sdk::ruma::OwnedUserId::try_from(&*sender_user_id)
            .map_err(|_| FfiError::Msg("invalid user id".into()))?;
        let is_me = me.as_str() == sender_user_id;

        let sender_level: i64 = effective_user_level(room, &power_levels, sender_id.as_ref());

        let events_default: i64 = power_levels.events_default.into();
        let state_default: i64 = power_levels.state_default.into();

        let edit = {
            if is_me {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::hidden()
            }
        };

        let delete = {
            if is_me {
                ActionAvailability::enabled()
            } else {
                let min_level: i64 = power_levels.redact.into();
                if my_level >= min_level && my_level > sender_level {
                    ActionAvailability::enabled()
                } else if my_level < min_level {
                    ActionAvailability::disabled(
                        "You don't have permission to delete others' messages",
                    )
                } else {
                    ActionAvailability::disabled(
                        "You cannot delete messages from users with equal or higher power level",
                    )
                }
            }
        };

        let pin = {
            let min_level = power_levels
                .events
                .get(&matrix_sdk::ruma::events::TimelineEventType::RoomPinnedEvents)
                .copied()
                .map(|v| v.into())
                .unwrap_or(state_default);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to pin messages")
            }
        };

        let unpin = pin.clone();

        let react = {
            let min_level = power_levels
                .events
                .get(&matrix_sdk::ruma::events::TimelineEventType::Reaction)
                .copied()
                .map(|v| v.into())
                .unwrap_or(events_default);
            if my_level >= min_level {
                ActionAvailability::enabled()
            } else {
                ActionAvailability::disabled("You don't have permission to react")
            }
        };

        Ok(MessageActionState {
            room_id: room.room_id().to_string(),
            event_id: event_id.to_string(),
            edit,
            delete,
            pin,
            unpin,
            react,
        })
    }

    pub async fn message_action_state(
        &self,
        room_id: String,
        event_id: String,
        sender_user_id: String,
    ) -> Result<MessageActionState, FfiError> {
        let room = self.require_room(&room_id)?;
        self.resolve_message_action_state_impl(&room, &event_id, &sender_user_id)
            .await
    }

    pub async fn list_members(&self, room_id: String) -> Result<Vec<MemberSummary>, FfiError> {
        let room = self.require_room(&room_id)?;
        let me = self.sdk.user_id();
        let members = match room.members(RoomMemberships::ACTIVE).await {
            Ok(members) => members,
            Err(_) => room.members_no_sync(RoomMemberships::ACTIVE).await.ffi()?,
        };
        Ok(members.iter().map(|m| ffi_member_summary(m, me)).collect())
    }

    /// Banned users are excluded from `list_members`, so without this the unban
    /// action in `moderation_actions` can never be reached from the member list.
    pub async fn list_banned_members(
        &self,
        room_id: String,
    ) -> Result<Vec<MemberSummary>, FfiError> {
        let room = self.require_room(&room_id)?;
        let me = self.sdk.user_id();
        let members = match room.members(RoomMemberships::BAN).await {
            Ok(members) => members,
            Err(_) => room.members_no_sync(RoomMemberships::BAN).await.ffi()?,
        };
        Ok(members.iter().map(|m| ffi_member_summary(m, me)).collect())
    }

    pub async fn list_invited(&self) -> Result<Vec<RoomProfile>, FfiError> {
        let mut out = Vec::new();
        for room in self.sdk.invited_rooms() {
            out.push(self.build_room_profile(&room).await?);
        }
        Ok(out)
    }

    pub async fn room_inviter(&self, room_id: String) -> Result<Option<String>, FfiError> {
        let rid = Self::parse_rid(&room_id)?;
        let room = self.sdk.get_room(&rid).or_ffi("room not found")?;
        match room.invite_details().await {
            Ok(invite) => Ok(Some(invite.inviter_id.to_string())),
            Err(_) => Ok(None),
        }
    }

    pub async fn list_knock_requests(
        &self,
        room_id: String,
    ) -> Result<Vec<KnockRequestSummary>, FfiError> {
        let room = self.require_room(&room_id)?;
        let members = room.members(RoomMemberships::KNOCK).await.ffi()?;
        Ok(members
            .into_iter()
            .filter_map(|member| {
                let event = member.event();
                let event_id = event.event_id()?;
                Some(KnockRequestSummary {
                    event_id: event_id.to_string(),
                    user_id: member.user_id().to_string(),
                    display_name: member.display_name().map(|n| n.to_string()),
                    avatar_url: member.avatar_url().map(|u| u.to_string()),
                    reason: event.reason().map(|r| r.to_string()),
                    ts_ms: event.timestamp().map(u64::from),
                    is_seen: false,
                })
            })
            .collect())
    }

    pub(crate) async fn room_thread_unread_totals(room: &matrix_sdk::Room) -> (u64, u64, u64) {
        let counts = match room.thread_unread_counts().await {
            Ok(counts) => counts,
            Err(err) => {
                warn!("failed to read thread unread counts for {}: {err:?}", room.room_id());
                return (0, 0, 0);
            }
        };

        (
            counts.iter().map(|counts| counts.unread_messages).sum(),
            counts.iter().map(|counts| counts.unread_notifications).sum(),
            counts.iter().map(|counts| counts.unread_mentions).sum(),
        )
    }

    pub async fn room_unread_stats(
        &self,
        room_id: String,
    ) -> Result<Option<UnreadStats>, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let counts = room.unread_notification_counts();
        Ok(Some(UnreadStats {
            messages: room.num_unread_messages(),
            notifications: room.num_unread_notifications(),
            mentions: room.num_unread_mentions(),
            server_notifications: counts.notification_count,
            server_mentions: counts.highlight_count,
        }))
    }

    pub(crate) fn snapshot_room_call_state(room: &matrix_sdk::Room) -> RoomCallState {
        RoomCallState {
            has_active_call: room.has_active_room_call(),
            active_participants: room
                .active_room_call_participants()
                .iter()
                .map(ToString::to_string)
                .collect(),
            call_is_audio: room_call_is_audio(room),
        }
    }

    pub async fn room_call_state(
        &self,
        room_id: String,
    ) -> Result<Option<RoomCallState>, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        Ok(Some(Self::snapshot_room_call_state(&room)))
    }

    pub(crate) fn snapshot_join_rule(room: &matrix_sdk::Room) -> Option<RoomJoinRule> {
        use matrix_sdk::ruma::events::room::join_rules::JoinRule;
        match room.join_rule() {
            Some(JoinRule::Public) => Some(RoomJoinRule::Public),
            Some(JoinRule::Invite) => Some(RoomJoinRule::Invite),
            Some(JoinRule::Knock) => Some(RoomJoinRule::Knock),
            Some(JoinRule::Restricted(_)) => Some(RoomJoinRule::Restricted),
            Some(JoinRule::KnockRestricted(_)) => Some(RoomJoinRule::KnockRestricted),
            _ => None,
        }
    }

    pub(crate) fn snapshot_history_visibility(
        room: &matrix_sdk::Room,
    ) -> Option<RoomHistoryVisibility> {
        use matrix_sdk::ruma::events::room::history_visibility::HistoryVisibility;
        Some(match room.history_visibility_or_default() {
            HistoryVisibility::Invited => RoomHistoryVisibility::Invited,
            HistoryVisibility::Joined => RoomHistoryVisibility::Joined,
            HistoryVisibility::Shared => RoomHistoryVisibility::Shared,
            HistoryVisibility::WorldReadable => RoomHistoryVisibility::WorldReadable,
            _ => return None,
        })
    }

    pub(crate) fn room_membership_of(&self, room_id: &OwnedRoomId) -> Option<RoomListMembership> {
        self.sdk
            .get_room(room_id)
            .map(|room| room_list_membership(&room))
    }

    pub async fn room_membership(
        &self,
        room_id: String,
    ) -> Result<Option<RoomListMembership>, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        Ok(self.room_membership_of(&rid))
    }

    pub async fn build_room_info_snapshot(
        &self,
        room: &Room,
    ) -> Result<RoomInfoSnapshot, FfiError> {
        use matrix_sdk::ruma::events::{
            StateEventType,
            room::power_levels::{RoomPowerLevels as RumaLevels, RoomPowerLevelsSource},
        };

        let profile = self.build_room_profile(room).await?;
        let observed = match room.power_levels().await {
            Ok(levels) => Some(levels),
            Err(matrix_sdk_base::Error::InsufficientData) if room.is_state_fully_synced() => {
                match (
                    room.version().and_then(|version| version.rules()),
                    room.creators(),
                    room.get_state_event(StateEventType::RoomPowerLevels, "").await,
                ) {
                    (Some(rules), Some(creators), Ok(None)) => Some(RumaLevels::new(
                        RoomPowerLevelsSource::None,
                        &rules.authorization,
                        creators,
                    )),
                    _ => None,
                }
            }
            Err(_) => None,
        };
        let can_mention_room = if profile.is_dm || room.state() != RoomState::Joined {
            Some(false)
        } else {
            observed
                .as_ref()
                .map(|levels| levels.user_can_trigger_room_notification(room.own_user_id()))
        };
        let levels = match observed {
            Some(levels) => levels,
            None => room.power_levels_or_default().await,
        };
        let power_levels = map_room_power_levels(room, &levels);
        let action_state = self.resolve_room_action_state_impl(room).await?;
        let pinned_event_ids = room
            .pinned_event_ids()
            .map(|ids| ids.iter().map(|id| id.to_string()).collect::<Vec<String>>());
        Ok(RoomInfoSnapshot {
            room_id: room.room_id().to_string(),
            profile,
            power_levels,
            action_state,
            call_state: Self::snapshot_room_call_state(room),
            membership: room_list_membership(room),
            join_rule: Self::snapshot_join_rule(room),
            history_visibility: Self::snapshot_history_visibility(room),
            pinned_event_ids,
            can_mention_room,
        })
    }

    pub async fn room_info_snapshot(
        &self,
        room_id: String,
    ) -> Result<Option<RoomInfoSnapshot>, FfiError> {
        let room = self.require_room(&room_id)?;
        self.build_room_info_snapshot(&room)
            .await
            .map(Some)
            .map_err(|error| {
                warn!(room_id = %room_id, "room_info_snapshot failed: {error}");
                error
            })
    }

    pub async fn room_tags(&self, room_id: String) -> Result<Option<RoomTags>, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        Ok(Some(RoomTags {
            is_favourite: room.is_favourite(),
            is_low_priority: room.is_low_priority(),
        }))
    }

    pub async fn set_room_favourite(&self, room_id: String, fav: bool) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        room.set_is_favourite(fav, None).await.ffi()
    }

    pub async fn set_room_low_priority(&self, room_id: String, low: bool) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        room.set_is_low_priority(low, None).await.ffi()
    }

    pub async fn room_notification_mode(
        &self,
        room_id: String,
    ) -> Result<Option<FfiRoomNotificationMode>, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let mode = room
            .notification_mode()
            .await
            .ok_or_else(|| FfiError::Msg("notification mode unavailable".into()))?;
        Ok(Some(ffi_notification_mode(mode)))
    }

    pub async fn user_defined_room_notification_mode(
        &self,
        room_id: String,
    ) -> Result<Option<FfiRoomNotificationMode>, FfiError> {
        let rid = Self::parse_rid(&room_id)?;
        let mode = self
            .sdk
            .notification_settings()
            .await
            .get_user_defined_room_notification_mode(rid.as_ref())
            .await;
        Ok(mode.map(ffi_notification_mode))
    }

    pub async fn set_room_notification_mode(
        &self,
        room_id: String,
        mode: FfiRoomNotificationMode,
    ) -> Result<(), FfiError> {
        let rid = Self::parse_rid(&room_id)?;
        let sdk_mode = match mode {
            FfiRoomNotificationMode::AllMessages => RoomNotificationMode::AllMessages,
            FfiRoomNotificationMode::MentionsAndKeywordsOnly => {
                RoomNotificationMode::MentionsAndKeywordsOnly
            }
            FfiRoomNotificationMode::Mute => RoomNotificationMode::Mute,
        };
        self.sdk
            .notification_settings()
            .await
            .set_room_notification_mode(rid.as_ref(), sdk_mode)
            .await
            .ffi()
    }

    pub async fn push_rules(&self) -> Result<Vec<FfiPushRule>, FfiError> {
        use matrix_sdk::ruma::push::AnyPushRuleRef;
        let settings = self.sdk.notification_settings().await;
        let ruleset = settings.ruleset().await;
        let mut result = Vec::new();
        for rule in ruleset.iter() {
            let kind = match rule {
                AnyPushRuleRef::Override(_) => FfiPushRuleKind::Override,
                AnyPushRuleRef::Underride(_) => FfiPushRuleKind::Underride,
                AnyPushRuleRef::Sender(_) => FfiPushRuleKind::Sender,
                AnyPushRuleRef::Room(_) => FfiPushRuleKind::Room,
                _ => FfiPushRuleKind::Content,
            };
            result.push(FfiPushRule {
                kind,
                rule_id: rule.rule_id().to_string(),
                enabled: rule.enabled(),
                is_default: rule.is_server_default(),
                actions: rule.actions().iter().map(|action| format!("{action:?}")).collect(),
            });
        }
        Ok(result)
    }

    pub async fn optimize_stores(&self) -> Result<(), FfiError> {
        self.sdk.optimize_stores().await.ffi()
    }

    pub async fn store_sizes(&self) -> Result<FfiStoreSizes, FfiError> {
        let sizes = self.sdk.get_store_sizes().await.ffi()?;
        Ok(FfiStoreSizes {
            crypto_store_bytes: sizes.crypto_store.map(|value| value as u64),
            state_store_bytes: sizes.state_store.map(|value| value as u64),
            event_cache_store_bytes: sizes.event_cache_store.map(|value| value as u64),
            media_store_bytes: sizes.media_store.map(|value| value as u64),
        })
    }

    pub async fn is_push_rule_enabled(
        &self,
        kind: FfiPushRuleKind,
        rule_id: String,
    ) -> Result<bool, FfiError> {
        use matrix_sdk::ruma::push::RuleKind;
        let rk = match kind {
            FfiPushRuleKind::Override => RuleKind::Override,
            FfiPushRuleKind::Underride => RuleKind::Underride,
            FfiPushRuleKind::Sender => RuleKind::Sender,
            FfiPushRuleKind::Room => RuleKind::Room,
            FfiPushRuleKind::Content => RuleKind::Content,
        };
        self.sdk
            .notification_settings()
            .await
            .is_push_rule_enabled(rk, &rule_id)
            .await
            .ffi()
    }

    pub async fn set_push_rule_enabled(
        &self,
        kind: FfiPushRuleKind,
        rule_id: String,
        enabled: bool,
    ) -> Result<(), FfiError> {
        use matrix_sdk::ruma::push::RuleKind;
        let rk = match kind {
            FfiPushRuleKind::Override => RuleKind::Override,
            FfiPushRuleKind::Underride => RuleKind::Underride,
            FfiPushRuleKind::Sender => RuleKind::Sender,
            FfiPushRuleKind::Room => RuleKind::Room,
            FfiPushRuleKind::Content => RuleKind::Content,
        };
        self.sdk
            .notification_settings()
            .await
            .set_push_rule_enabled(rk, &rule_id, enabled)
            .await
            .ffi()
    }

    pub async fn get_notification_keywords(&self) -> Result<Vec<String>, FfiError> {
        let settings = self.sdk.notification_settings().await;
        Ok(settings.enabled_keywords().await.into_iter().collect())
    }

    pub async fn add_notification_keyword(&self, keyword: String) -> Result<(), FfiError> {
        let keyword = keyword.trim().to_owned();
        if keyword.is_empty() {
            return Ok(());
        }
        let settings = self.sdk.notification_settings().await;
        settings.add_keyword(keyword).await.ffi()
    }

    pub async fn remove_notification_keyword(&self, keyword: String) -> Result<(), FfiError> {
        let settings = self.sdk.notification_settings().await;
        settings.remove_keyword(&keyword).await.ffi()
    }

    pub async fn is_reaction_notifications_enabled(&self) -> Result<bool, FfiError> {
        use matrix_sdk::ruma::push::RuleKind;

        let settings = self.sdk.notification_settings().await;
        let ruleset = settings.ruleset().await;

        Ok(ruleset
            .get(RuleKind::Override, REACTION_NOTIFY_RULE_ID)
            .map(|rule| rule.enabled())
            .unwrap_or(false))
    }

    pub async fn set_reaction_notifications_enabled(&self, enabled: bool) -> Result<(), FfiError> {
        use matrix_sdk::ruma::push::{Action, PushCondition, RuleKind, Tweak};

        let settings = self.sdk.notification_settings().await;
        let rule_exists = settings
            .ruleset()
            .await
            .get(RuleKind::Override, REACTION_NOTIFY_RULE_ID)
            .is_some();

        if enabled {
            if !rule_exists {
                settings
                    .create_custom_conditional_push_rule(
                        REACTION_NOTIFY_RULE_ID.to_owned(),
                        RuleKind::Override,
                        vec![
                            Action::Notify,
                            Action::SetTweak(Tweak::Highlight(
                                matrix_sdk::ruma::push::HighlightTweakValue::No,
                            )),
                        ],
                        vec![PushCondition::EventMatch(
                            matrix_sdk::ruma::push::EventMatchConditionData::new(
                                "type".to_owned(),
                                "m.reaction".to_owned(),
                            ),
                        )],
                    )
                    .await
                    .map_err(|e| FfiError::Msg(e.to_string()))?;
            }

            settings
                .set_push_rule_enabled(RuleKind::Override, REACTION_NOTIFY_RULE_ID, true)
                .await
                .map_err(|e| FfiError::Msg(e.to_string()))?;

            settings
                .set_push_rule_enabled(RuleKind::Override, ".m.rule.reaction", false)
                .await
                .map_err(|e| FfiError::Msg(e.to_string()))?;
        } else {
            match settings
                .set_push_rule_enabled(RuleKind::Override, REACTION_NOTIFY_RULE_ID, false)
                .await
            {
                Ok(()) => {}
                Err(e) if e.is_rule_not_found() => {}
                Err(e) => return Err(FfiError::Msg(e.to_string())),
            }

            settings
                .set_push_rule_enabled(RuleKind::Override, ".m.rule.reaction", true)
                .await
                .map_err(|e| FfiError::Msg(e.to_string()))?;
        }

        Ok(())
    }

    pub async fn get_default_room_notification_mode(
        &self,
        is_encrypted: bool,
        is_one_to_one: bool,
    ) -> Result<FfiRoomNotificationMode, FfiError> {
        use matrix_sdk::notification_settings::{IsEncrypted, IsOneToOne};
        let enc = if is_encrypted {
            IsEncrypted::Yes
        } else {
            IsEncrypted::No
        };
        let oto = if is_one_to_one {
            IsOneToOne::Yes
        } else {
            IsOneToOne::No
        };
        let mode = self
            .sdk
            .notification_settings()
            .await
            .get_default_room_notification_mode(enc, oto)
            .await;
        Ok(match mode {
            RoomNotificationMode::AllMessages => FfiRoomNotificationMode::AllMessages,
            RoomNotificationMode::MentionsAndKeywordsOnly => {
                FfiRoomNotificationMode::MentionsAndKeywordsOnly
            }
            RoomNotificationMode::Mute => FfiRoomNotificationMode::Mute,
        })
    }

    pub async fn set_default_room_notification_mode(
        &self,
        is_encrypted: bool,
        is_one_to_one: bool,
        mode: FfiRoomNotificationMode,
    ) -> Result<(), FfiError> {
        use matrix_sdk::notification_settings::{IsEncrypted, IsOneToOne};
        let enc = if is_encrypted {
            IsEncrypted::Yes
        } else {
            IsEncrypted::No
        };
        let oto = if is_one_to_one {
            IsOneToOne::Yes
        } else {
            IsOneToOne::No
        };
        let sdk_mode = match mode {
            FfiRoomNotificationMode::AllMessages => RoomNotificationMode::AllMessages,
            FfiRoomNotificationMode::MentionsAndKeywordsOnly => {
                RoomNotificationMode::MentionsAndKeywordsOnly
            }
            FfiRoomNotificationMode::Mute => RoomNotificationMode::Mute,
        };
        self.sdk
            .notification_settings()
            .await
            .set_default_room_notification_mode(enc, oto, sdk_mode)
            .await
            .ffi()
    }

    pub async fn get_pinned_events(&self, room_id: String) -> Option<Vec<String>> {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return None;
        };
        let Some(room) = self.sdk.get_room(&rid) else {
            return None;
        };
        room.pinned_event_ids()
            .map(|ids| ids.iter().map(|id| id.to_string()).collect())
    }

    pub async fn set_pinned_events(
        &self,
        room_id: String,
        event_ids: Vec<String>,
    ) -> Result<(), FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let parsed: Vec<_> = event_ids
            .iter()
            .filter_map(|id| EventId::parse(id).ok())
            .collect();
        room.send_state_event(RoomPinnedEventsEventContent::new(parsed))
            .await
            .ffi()
            .map(|_| ())
    }

    pub async fn set_room_name(&self, room_id: String, name: String) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        room.send_state_event(RoomNameEventContent::new(name))
            .await
            .ffi()
            .map(|_| ())
    }

    pub async fn set_room_topic(
        &self,
        room_id: String,
        topic: String,
        formatted_topic: Option<String>,
    ) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let content = match cleaned_formatted_body(formatted_topic.as_deref()) {
            Some(html) => RoomTopicEventContent::html(topic, html),
            None => RoomTopicEventContent::new(topic),
        };
        room.send_state_event(content).await.ffi().map(|_| ())
    }

    pub async fn set_room_display_name(
        &self,
        room_id: String,
        name: String,
    ) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        room.set_own_member_display_name(Some(name))
            .await
            .ffi()
            .map(|_| ())
    }

    pub async fn set_room_avatar(
        &self,
        room_id: String,
        bytes: Vec<u8>,
        mime: String,
    ) -> Result<String, FfiError> {
        let parsed = crate::image_packs::parse_avatar_mime(&mime)?;
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;

        let byte_len = bytes.len();
        let dimensions = imagesize::blob_size(&bytes)
            .ok()
            .map(|d| (d.width as u32, d.height as u32));

        let upload = self
            .sdk
            .media()
            .upload(&parsed, bytes, None)
            .await
            .map_err(FfiError::from)?;

        let mut info = AvatarImageInfo::new();
        info.mimetype = Some(parsed.to_string());
        info.size = UInt::new(byte_len as u64);
        info.width = dimensions.and_then(|(width, _)| UInt::new(width as u64));
        info.height = dimensions.and_then(|(_, height)| UInt::new(height as u64));

        let mut content = RoomAvatarEventContent::new();
        content.url = Some(upload.content_uri.clone());
        content.info = Some(Box::new(info));

        room.send_state_event(content).await.ffi()?;
        Ok(upload.content_uri.to_string())
    }

    pub async fn set_room_avatar_from_mxc(
        &self,
        room_id: String,
        mxc: String,
    ) -> Result<(), FfiError> {
        let uri = <&matrix_sdk::ruma::MxcUri>::try_from(mxc.as_str())
            .map_err(|e| FfiError::Msg(e.to_string()))?;
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        room.set_avatar_url(uri, None).await.ffi()?;
        Ok(())
    }

    pub async fn remove_room_avatar(&self, room_id: String) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        room.send_state_event(RoomAvatarEventContent::new())
            .await
            .ffi()
            .map(|_| ())
    }

    pub async fn dm_peer_user_id(&self, room_id: String) -> Result<Option<String>, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let me = self
            .sdk
            .user_id()
            .ok_or_else(|| FfiError::Msg("not logged in".into()))?;
        let members = room.members(RoomMemberships::ACTIVE).await.ffi()?;
        Ok(members
            .into_iter()
            .find(|m| m.user_id() != me)
            .map(|m| m.user_id().to_string()))
    }

    pub async fn dm_peer_member(
        room: &Room,
        me: Option<&UserId>,
    ) -> Option<matrix_sdk::room::RoomMember> {
        let peer = room
            .direct_targets()
            .iter()
            .filter_map(|t| t.as_user_id())
            .find(|uid| me.map_or(true, |me| *uid != me))
            .map(|uid| uid.to_owned())?;
        room.get_member_no_sync(peer.as_ref()).await.ok().flatten()
    }

    pub async fn dm_peer_avatar_url(room: &Room, me: Option<&UserId>) -> Option<String> {
        Self::dm_peer_member(room, me)
            .await
            .and_then(|member| member.avatar_url().map(|mxc| mxc.to_string()))
    }

    fn member_action_target(
        &self,
        room_id: &str,
        user_id: &str,
    ) -> Result<(Room, OwnedUserId), FfiError> {
        let room = self
            .room(room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let uid =
            OwnedUserId::try_from(user_id).map_err(|_| FfiError::Msg("invalid user id".into()))?;
        Ok((room, uid))
    }

    pub async fn ban_user(
        &self,
        room_id: String,
        user_id: String,
        reason: Option<String>,
    ) -> Result<(), FfiError> {
        let (room, uid) = self.member_action_target(&room_id, &user_id)?;
        room.ban_user(uid.as_ref(), reason.as_deref()).await.ffi()
    }

    pub async fn unban_user(
        &self,
        room_id: String,
        user_id: String,
        reason: Option<String>,
    ) -> Result<(), FfiError> {
        let (room, uid) = self.member_action_target(&room_id, &user_id)?;
        room.unban_user(uid.as_ref(), reason.as_deref()).await.ffi()
    }

    pub async fn kick_user(
        &self,
        room_id: String,
        user_id: String,
        reason: Option<String>,
    ) -> Result<(), FfiError> {
        let (room, uid) = self.member_action_target(&room_id, &user_id)?;
        room.kick_user(uid.as_ref(), reason.as_deref()).await.ffi()
    }

    pub async fn invite_user(&self, room_id: String, user_id: String) -> Result<(), FfiError> {
        let (room, uid) = self.member_action_target(&room_id, &user_id)?;
        map_invite_result(room.invite_user_by_id(uid.as_ref()).await)
    }

    pub async fn invite_blocked(&self) -> Result<Option<bool>, FfiError> {
        use matrix_sdk::ruma::events::invite_permission_config::InvitePermissionAction;

        Ok(self
            .read_invite_permission_config()
            .await?
            .default_action
            .map(|action| matches!(action, InvitePermissionAction::Block)))
    }

    pub async fn set_invite_blocked(&self, blocked: bool) -> Result<(), FfiError> {
        use matrix_sdk::ruma::events::invite_permission_config::InvitePermissionAction;

        let mut content = self.read_invite_permission_config().await?;
        content.default_action = blocked.then_some(InvitePermissionAction::Block);
        self.sdk.account().set_account_data(content).await.ffi()?;
        Ok(())
    }

    async fn read_invite_permission_config(
        &self,
    ) -> Result<InvitePermissionConfigEventContent, FfiError> {
        Ok(self
            .sdk
            .account()
            .account_data::<InvitePermissionConfigEventContent>()
            .await
            .ffi()?
            .and_then(|raw| raw.deserialize().ok())
            .unwrap_or_default())
    }

    pub async fn accept_invite(&self, room_id: String) -> Result<(), FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        self.sdk
            .join_room_by_id(&rid)
            .await
            .map_err(FfiError::from)
            .map(|_| ())
    }

    pub async fn leave_room(&self, room_id: String) -> Result<(), FfiError> {
        let rid = Self::parse_rid(&room_id)?;
        let Some(room) = self.sdk.get_room(&rid) else {
            return Ok(());
        };
        room.leave().await.ffi()?;
        let server_forgets = self
            .sdk
            .homeserver_capabilities()
            .forgets_room_when_leaving()
            .await
            .unwrap_or(true);
        if !server_forgets {
            let _ = room.forget().await;
        }
        Ok(())
    }

    pub async fn decline_call(
        &self,
        room_id: String,
        notification_event_id: String,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        let event_id = OwnedEventId::try_from(notification_event_id.as_str())
            .map_err(|_| ffi_err!("invalid event id"))?;
        let content = room.make_decline_call_event(&event_id).await.ffi()?;
        room.send(content).await.ffi().map(|_| ())
    }

    pub async fn accept_knock_request(
        &self,
        room_id: String,
        user_id: String,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        let uid = Self::parse_uid(&user_id)?;
        map_invite_result(room.invite_user_by_id(&uid).await)
    }

    pub async fn decline_knock_request(
        &self,
        room_id: String,
        user_id: String,
        reason: Option<String>,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        let uid = Self::parse_uid(&user_id)?;
        room.kick_user(&uid, reason.as_deref()).await.ffi()
    }

    pub async fn enable_room_encryption(&self, room_id: String) -> Result<(), FfiError> {
        let room = self
            .room(&room_id)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        room.enable_encryption().await.ffi()
    }

    pub async fn get_user_power_level(&self, room_id: String, user_id: String) -> i64 {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return -1;
        };
        let Some(room) = self.sdk.get_room(&rid) else {
            return -1;
        };
        let Ok(uid) = UserId::parse(&user_id) else {
            return -1;
        };
        match room.get_user_power_level(&uid).await {
            Ok(UserPowerLevel::Infinite) => INFINITE_POWER_LEVEL,
            Ok(UserPowerLevel::Int(v)) => ui_power_level(v.into()),
            _ => -1,
        }
    }

    pub async fn room_power_levels(&self, room_id: String) -> Result<RoomPowerLevels, FfiError> {
        let room = self.require_room(&room_id)?;
        let levels = room.power_levels_or_default().await;
        Ok(map_room_power_levels(&room, &levels))
    }

    pub async fn update_power_level_for_user(
        &self,
        room_id: String,
        user_id: String,
        power_level: i64,
    ) -> Result<(), FfiError> {
        use matrix_sdk::ruma::Int;
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return Err(FfiError::Msg("bad room id".into()));
        };
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let uid = UserId::parse(&user_id).map_err(|e| FfiError::Msg(e.to_string()))?;
        let level =
            Int::new(power_level).ok_or_else(|| FfiError::Msg("invalid power level".into()))?;
        room.update_power_levels(vec![(&uid, level)])
            .await
            .map_err(|e| FfiError::Msg(e.to_string()))?;
        Ok(())
    }

    pub async fn apply_power_level_changes(
        &self,
        room_id: String,
        changes: RoomPowerLevelChanges,
    ) -> Result<(), FfiError> {
        use matrix_sdk::room::power_levels::RoomPowerLevelChanges as SdkChanges;
        let room = self.require_room(&room_id)?;
        let sdk = SdkChanges {
            users_default: changes.users_default,
            events_default: changes.events_default,
            state_default: changes.state_default,
            ban: changes.ban,
            kick: changes.kick,
            redact: changes.redact,
            invite: changes.invite,
            room_name: changes.room_name,
            room_avatar: changes.room_avatar,
            room_topic: changes.room_topic,
            space_child: changes.space_child,
            beacon: changes.beacon,
            beacon_info: changes.beacon_info,
        };
        room.apply_power_level_changes(sdk).await.ffi()
    }

    pub async fn can_user_ban(&self, room_id: String, user_id: String) -> Result<bool, FfiError> {
        let room = self.require_room(&room_id)?;
        let uid = Self::parse_uid(&user_id)?;
        let levels = room.power_levels_or_default().await;
        Ok(levels.user_can_ban(&uid))
    }

    pub async fn can_user_invite(
        &self,
        room_id: String,
        user_id: String,
    ) -> Result<bool, FfiError> {
        let room = self.require_room(&room_id)?;
        let uid = Self::parse_uid(&user_id)?;
        let levels = room.power_levels_or_default().await;
        Ok(levels.user_can_invite(&uid))
    }

    pub async fn can_user_redact_other(
        &self,
        room_id: String,
        user_id: String,
    ) -> Result<bool, FfiError> {
        let room = self.require_room(&room_id)?;
        let uid = Self::parse_uid(&user_id)?;
        let levels = room.power_levels_or_default().await;
        Ok(levels.user_can_redact_event_of_other(&uid))
    }

    pub async fn recover_with_key(&self, recovery_key: String) -> bool {
        self.sdk
            .encryption()
            .recovery()
            .recover(&recovery_key)
            .await
            .is_ok()
    }

    pub async fn backup_exists_on_server(&self, fetch: bool) -> bool {
        let backups = self.sdk.encryption().backups();
        if fetch {
            backups.fetch_exists_on_server().await.unwrap_or(false)
        } else {
            backups.exists_on_server().await.unwrap_or(false)
        }
    }

    pub async fn set_key_backup_enabled(&self, enabled: bool) -> bool {
        let backups = self.sdk.encryption().backups();
        let updated = if enabled {
            backups.create().await.is_ok()
        } else {
            backups.disable().await.is_ok()
        };
        if updated {
            if let Err(e) = self
                .sdk
                .account()
                .set_account_data(KeyBackupEventContent::new(enabled))
                .await
            {
                warn!("failed to record key backup preference: {e:?}");
            }
        }
        updated
    }

    pub async fn room_send_queue_set_enabled(&self, room_id: String, enabled: bool) -> bool {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return false;
        };
        let Some(room) = self.sdk.get_room(&rid) else {
            return false;
        };
        room.send_queue().set_enabled(enabled);
        true
    }

    /// Uploads arbitrary bytes and returns the resulting `mxc://` URI.
    ///
    /// The spec wants a spoiler's plaintext `body` fallback to point at a
    /// placeholder image so the redacted text is absent from notifications and
    /// from clients that only read `body`.
    pub async fn upload_bytes(&self, bytes: Vec<u8>, mime: String) -> Result<String, FfiError> {
        let parsed: mime::Mime = mime
            .parse()
            .map_err(|_| FfiError::Msg(format!("unsupported media type {mime:?}")))?;
        let response = self
            .sdk
            .media()
            .upload(&parsed, bytes, None)
            .await
            .map_err(FfiError::from)?;
        Ok(response.content_uri.to_string())
    }

    fn attachment_content(
        att: AttachmentInfo,
        body: Option<String>,
        formatted_body: Option<String>,
    ) -> Result<RoomMessageEventContent, FfiError> {
        let typed_caption = body.filter(|b| !b.trim().is_empty());
        let formatted = typed_caption.as_ref().and_then(|_| {
            formatted_body
                .filter(|f| !f.trim().is_empty())
                .map(matrix_sdk::ruma::events::room::message::FormattedBody::html)
        });
        let default_caption = match att.kind {
            AttachmentKind::Image => "Image",
            AttachmentKind::Video => "Video",
            AttachmentKind::Audio => "Audio",
            AttachmentKind::File => "File",
        };
        // MSC 2530 body-as-caption: typed caption -> body=caption, filename=Some(original);
        // no caption -> body=original filename (or default), filename=None.
        let no_caption_body = att
            .file_name
            .clone()
            .filter(|n| !n.trim().is_empty())
            .unwrap_or_else(|| default_caption.to_string());
        let media_source = if let Some(enc) = att.encrypted.as_ref() {
            let ef: EncryptedFile = match serde_json::from_str(&enc.json) {
                Ok(f) => f,
                Err(e) => return Err(FfiError::Msg(format!("invalid encrypted file: {e}"))),
            };
            MediaSource::Encrypted(Box::new(ef))
        } else {
            MediaSource::Plain(att.mxc_uri.clone().into())
        };
        let msgtype = match att.kind {
            AttachmentKind::Image => {
                let mut info = ImageInfo::new();
                info.mimetype = att.mime.clone();
                info.size = att.size_bytes.and_then(UInt::new);
                info.width = att.width.map(UInt::from);
                info.height = att.height.map(UInt::from);
                let mut img = match typed_caption.clone() {
                    Some(c) => {
                        let mut content = ImageMessageEventContent::new(c, media_source);
                        content.filename = att.file_name.clone();
                        content.formatted = formatted.clone();
                        content
                    }
                    None => ImageMessageEventContent::new(no_caption_body.clone(), media_source),
                };
                img.info = Some(Box::new(info));
                MessageType::Image(img)
            }
            AttachmentKind::Video => {
                let mut info = VideoInfo::new();
                info.mimetype = att.mime.clone();
                info.size = att.size_bytes.and_then(UInt::new);
                info.width = att.width.map(UInt::from);
                info.height = att.height.map(UInt::from);
                info.duration = att.duration_ms.map(Duration::from_millis);
                info.blurhash = att.blurhash.clone();
                if let Some(thumb_mxc) = att
                    .thumbnail_mxc_uri
                    .as_ref()
                    .filter(|thumb| thumb.as_str() != att.mxc_uri.as_str())
                {
                    info.thumbnail_source = Some(MediaSource::Plain(thumb_mxc.clone().into()));
                } else if let Some(enc) = att.thumbnail_encrypted.as_ref() {
                    let is_main_file = att
                        .encrypted
                        .as_ref()
                        .is_some_and(|main| main.url == enc.url);
                    if !is_main_file
                        && let Ok(ef) = serde_json::from_str::<EncryptedFile>(&enc.json)
                    {
                        info.thumbnail_source = Some(MediaSource::Encrypted(Box::new(ef)));
                    }
                }
                let mut vid = match typed_caption.clone() {
                    Some(c) => {
                        let mut content = VideoMessageEventContent::new(c, media_source);
                        content.filename = att.file_name.clone();
                        content.formatted = formatted.clone();
                        content
                    }
                    None => VideoMessageEventContent::new(no_caption_body.clone(), media_source),
                };
                vid.info = Some(Box::new(info));
                MessageType::Video(vid)
            }
            AttachmentKind::File => {
                let mut info = matrix_sdk::ruma::events::room::message::FileInfo::new();
                info.mimetype = att.mime.clone();
                info.size = att.size_bytes.and_then(UInt::new);
                let mut file = match typed_caption.clone() {
                    Some(c) => {
                        let mut content = FileMessageEventContent::new(c, media_source);
                        content.filename = att.file_name.clone();
                        content.formatted = formatted.clone();
                        content
                    }
                    None => FileMessageEventContent::new(no_caption_body.clone(), media_source),
                };
                file.info = Some(Box::new(info));
                MessageType::File(file)
            }
            AttachmentKind::Audio => {
                let mut info = AudioInfo::new();
                info.mimetype = att.mime.clone();
                info.size = att.size_bytes.and_then(UInt::new);
                info.duration = att.duration_ms.map(Duration::from_millis);
                let mut audio = match typed_caption.clone() {
                    Some(c) => {
                        let mut content = AudioMessageEventContent::new(c, media_source);
                        content.filename = att.file_name.clone();
                        content.formatted = formatted.clone();
                        content
                    }
                    None => AudioMessageEventContent::new(no_caption_body.clone(), media_source),
                };
                if let (Some(dur_ms), Some(wave)) = (att.duration_ms, att.waveform.clone()) {
                    if !wave.is_empty() {
                        use matrix_sdk::ruma::events::room::message::{
                            UnstableAmplitude, UnstableAudioDetailsContentBlock,
                        };
                        let waveform: Vec<UnstableAmplitude> = wave
                            .iter()
                            .map(|v| {
                                ((v.clamp(0.0, 1.0) * UnstableAmplitude::MAX as f32) as u16).into()
                            })
                            .collect();
                        audio.audio = Some(UnstableAudioDetailsContentBlock::new(
                            Duration::from_millis(dur_ms),
                            waveform,
                        ));
                    }
                }
                if att.is_voice == Some(true) {
                    use matrix_sdk::ruma::events::room::message::UnstableVoiceContentBlock;
                    audio.voice = Some(UnstableVoiceContentBlock::new());
                }
                audio.info = Some(Box::new(info));
                MessageType::Audio(audio)
            }
        };
        Ok(RoomMessageEventContent::new(msgtype))
    }

    pub async fn send_existing_attachment(
        &self,
        room_id: String,
        att: AttachmentInfo,
        body: Option<String>,
        formatted_body: Option<String>,
    ) -> Result<(), FfiError> {
        let content = Self::attachment_content(att, body, formatted_body)?;
        let Some(tl) = self.timeline(&room_id).await else {
            return Err(FfiError::Msg("timeline not found".into()));
        };
        tl.send(content.into()).await.ffi().map(|_| ())
    }

    async fn send_delayed_raw(
        &self,
        room_id: &str,
        event_type: &str,
        content: serde_json::Value,
        delay_ms: u64,
    ) -> Result<String, FfiError> {
        if !self.supports_delayed_events().await? {
            return Err(FfiError::Msg("homeserver does not support delayed events".into()));
        }
        let room = self.room(room_id).ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let response = room
            .send_raw(event_type, content)
            .into_delayed(Duration::from_millis(delay_ms))
            .await
            .ffi()?;
        if response.delay_id.is_empty() {
            return Err(FfiError::Msg("homeserver did not schedule the message".into()));
        }
        Ok(response.delay_id)
    }

    pub async fn send_delayed_raw_json(
        &self,
        room_id: String,
        event_type: String,
        content_json: String,
        delay_ms: u64,
    ) -> Result<String, FfiError> {
        let mut value: serde_json::Value =
            serde_json::from_str(&content_json).map_err(|e| FfiError::Msg(e.to_string()))?;
        if event_type == "m.room.message"
            && let Some(content) = value.as_object_mut()
        {
            let body = content.get("body").and_then(|body| body.as_str()).unwrap_or_default().to_owned();
            let formatted = content.get("formatted_body").and_then(|html| html.as_str()).map(str::to_owned);
            if let Some(mentions) = mentions_for(&body, formatted.as_deref())
                && content.get("m.mentions").is_none()
            {
                content.insert(
                    "m.mentions".to_owned(),
                    serde_json::to_value(mentions).map_err(|e| FfiError::Msg(e.to_string()))?,
                );
            }
            if let Some(cleaned) = cleaned_formatted_body(formatted.as_deref()) {
                content.insert("formatted_body".to_owned(), serde_json::Value::String(cleaned));
            }
        }
        self.send_delayed_raw(&room_id, &event_type, value, delay_ms).await
    }

    pub async fn upload_attachment_for_delayed(
        &self,
        path: String,
        mime: String,
        filename: String,
    ) -> Result<String, FfiError> {
        use crate::types::AttachmentKind;
        let data = std::fs::read(&path)
            .map_err(|e| FfiError::Msg(format!("cannot read file: {e}")))?;
        let uri = self.upload_bytes(data.clone(), mime.clone()).await?;
        let kind = if mime.starts_with("image/") {
            AttachmentKind::Image
        } else if mime.starts_with("video/") {
            AttachmentKind::Video
        } else if mime.starts_with("audio/") {
            AttachmentKind::Audio
        } else {
            AttachmentKind::File
        };
        let info = AttachmentInfo {
            kind,
            mxc_uri: uri,
            file_name: Some(filename),
            mime: Some(mime),
            size_bytes: Some(data.len() as u64),
            width: None,
            height: None,
            duration_ms: None,
            thumbnail_mxc_uri: None,
            encrypted: None,
            thumbnail_encrypted: None,
            waveform: None,
            is_voice: None,
            blurhash: None,
        };
        serde_json::to_string(&info).map_err(|e| FfiError::Msg(e.to_string()))
    }

    pub async fn send_delayed_attachment(
        &self,
        room_id: String,
        att: AttachmentInfo,
        body: Option<String>,
        formatted_body: Option<String>,
        delay_ms: u64,
    ) -> Result<String, FfiError> {
        let content = Self::attachment_content(att, body, formatted_body)?;
        self.send_delayed_raw(&room_id, "m.room.message", serde_json::to_value(content).ffi()?, delay_ms)
            .await
    }

    pub async fn send_delayed_poll(
        &self,
        room_id: String,
        question: String,
        answers: Vec<String>,
        max_selections: u64,
        delay_ms: u64,
    ) -> Result<String, FfiError> {
        let def = PollDefinition {
            question,
            answers,
            kind: PollKind::Disclosed,
            max_selections: max_selections as u32,
        };
        let content = build_unstable_poll_content(&def)?;
        let value = serde_json::to_value(content).ffi()?;
        self.send_delayed_raw(&room_id, "org.matrix.msc3381.poll.start", value, delay_ms)
            .await
    }

    pub async fn reactions_for_event(
        &self,
        room_id: String,
        event_id: String,
    ) -> Vec<ReactionSummary> {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return vec![];
        };
        let Ok(eid) = OwnedEventId::try_from(event_id) else {
            return vec![];
        };
        let Some(tl) = self.timeline_mgr.timeline_for(&rid).await else {
            return vec![];
        };
        let Some(item) = tl.item_by_event_id(&eid).await else {
            return vec![];
        };
        let me = self.sdk.user_id();
        let mut out = Vec::new();
        {
            let reactions = item.reactions();
            for (key, by_sender) in reactions.iter() {
                let live: Vec<_> = by_sender
                    .iter()
                    .filter(|(_, info)| {
                        !matches!(
                            info.send_state,
                            Some(matrix_sdk_ui::timeline::EventSendState::SendingFailed { .. })
                        )
                    })
                    .collect();
                if live.is_empty() {
                    continue;
                }
                let count = live.len() as u32;
                let mine = me
                    .map(|u| live.iter().any(|(sender, _)| *sender == u))
                    .unwrap_or(false);
                let user_ids: Vec<String> =
                    live.iter().map(|(u, _)| u.to_string()).collect();
                out.push(ReactionSummary {
                    key: key.to_string(),
                    count,
                    mine,
                    user_ids,
                });
            }
        }
        out
    }

    pub async fn reactions_batch(
        &self,
        room_id: String,
        event_ids: Vec<String>,
    ) -> HashMap<String, Vec<ReactionSummary>> {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return HashMap::new();
        };
        let me = self.sdk.user_id();
        let mut result = HashMap::new();
        for eid_str in event_ids {
            let Ok(eid) = OwnedEventId::try_from(eid_str.clone()) else {
                continue;
            };
            let Some(tl) = self.timeline_mgr.timeline_for(&rid).await else {
                continue;
            };
            let _ = tl.fetch_details_for_event(eid.as_ref()).await;
            let Some(item) = tl.item_by_event_id(&eid).await else {
                continue;
            };
            let mut summaries = Vec::new();
            {
                let reactions = item.reactions();
                for (key, senders) in reactions.iter() {
                    let live: Vec<_> = senders
                        .iter()
                        .filter(|(_, info)| {
                            !matches!(
                                info.send_state,
                                Some(matrix_sdk_ui::timeline::EventSendState::SendingFailed { .. })
                            )
                        })
                        .collect();
                    if live.is_empty() {
                        continue;
                    }
                    let count = live.len() as u32;
                    let mine = me
                        .map(|u| live.iter().any(|(s, _)| *s == u))
                        .unwrap_or(false);
                    let user_ids: Vec<String> =
                        live.iter().take(3).map(|(u, _)| u.to_string()).collect();
                    summaries.push(ReactionSummary {
                        key: key.clone(),
                        count,
                        mine,
                        user_ids,
                    });
                }
            }
            if !summaries.is_empty() {
                result.insert(eid_str, summaries);
            }
        }
        result
    }

    pub async fn ignore_user(&self, user_id: String) -> Result<(), FfiError> {
        let uid = Self::parse_uid(&user_id)?;
        self.sdk.account().ignore_user(&uid).await.ffi()
    }

    pub async fn unignore_user(&self, user_id: String) -> Result<(), FfiError> {
        let uid = Self::parse_uid(&user_id)?;
        self.sdk.account().unignore_user(&uid).await.ffi()
    }

    pub async fn list_image_packs(
        &self,
        room_id: String,
    ) -> Result<Vec<ImagePackSummary>, FfiError> {
        let rid = Self::parse_rid(&room_id)?;
        Ok(crate::image_packs::list_image_packs(&self.sdk, rid).await)
    }

    /// Discovery entry point: with `refresh` a scan connection pulls pack
    /// state for every joined room into the store first, then both paths read
    /// back the store. A failed scan still returns whatever the store holds.
    pub async fn list_all_image_packs(
        &self,
        refresh: bool,
    ) -> Result<Vec<ImagePackSummary>, FfiError> {
        if refresh && self.sdk.session_meta().is_some() {
            if let Err(error) = crate::image_packs::refresh_image_pack_state(&self.sdk).await {
                warn!("image pack discovery scan failed: {error}");
            }
        }
        Ok(crate::image_packs::list_all_image_packs(&self.sdk).await)
    }

    pub async fn set_image_pack_enabled(
        &self,
        room_id: String,
        state_key: String,
        enabled: bool,
    ) -> Result<(), FfiError> {
        let rid = Self::parse_rid(&room_id)?;
        self.sdk
            .account()
            .set_image_pack_enabled_globally(&rid, &state_key, enabled)
            .await
            .ffi()
    }

    pub async fn can_edit_image_packs(&self, room_id: String) -> Result<bool, FfiError> {
        let room = self.require_room(&room_id)?;
        Ok(crate::image_packs::can_edit_room_packs(&self.sdk, &room).await)
    }

    /// Create or replace one of a room's packs, returning the state key used.
    /// An empty `state_key` in [write](crate::image_packs::PackWrite) creates a
    /// new pack under a free key.
    pub async fn save_image_pack(
        &self,
        room_id: String,
        write_json: String,
    ) -> Result<String, FfiError> {
        let room = self.require_room(&room_id)?;
        let write: crate::image_packs::PackWrite = serde_json::from_str(&write_json)
            .map_err(|e| FfiError::Msg(format!("invalid image pack payload: {e}")))?;
        crate::image_packs::save_image_pack(&room, write).await
    }

    pub async fn remove_image_pack(
        &self,
        room_id: String,
        state_key: String,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        crate::image_packs::remove_image_pack(&room, state_key).await
    }

    /// Resolve collision-free shortcodes for a batch of images being added to
    /// one pack, so a multi-file drop cannot collapse onto a single entry.
    pub async fn suggest_image_shortcodes(
        &self,
        bases: Vec<String>,
        taken: Vec<String>,
    ) -> Result<Vec<String>, FfiError> {
        Ok(crate::image_packs::suggest_image_shortcodes(&bases, &taken))
    }

    pub async fn upload_pack_image(
        &self,
        bytes: Vec<u8>,
        mime: String,
    ) -> Result<crate::image_packs::UploadedPackImage, FfiError> {
        crate::image_packs::upload_pack_image(&self.sdk, bytes, &mime).await
    }

    /// `m.recent_emoji` in the order the spec stores it: most recent first.
    pub async fn recent_emoji(&self) -> Result<Vec<RecentEmojiEntry>, FfiError> {
        Ok(self
            .read_recent_emoji()
            .await?
            .recent_emoji
            .into_iter()
            .map(|entry| RecentEmojiEntry {
                emoji: entry.emoji,
                total: entry.total.try_into().unwrap_or(0),
            })
            .collect())
    }

    /// Records one use, keeping the list ordered and truncated as the spec asks.
    pub async fn record_emoji_use(&self, emoji: String) -> Result<(), FfiError> {
        let account = self.sdk.account();
        let mut content = self.read_recent_emoji().await?;
        content.increment_emoji_total(&emoji);
        account.set_account_data(content).await.ffi()?;
        Ok(())
    }

    async fn read_recent_emoji(
        &self,
    ) -> Result<matrix_sdk::ruma::events::recent_emoji::RecentEmojiEventContent, FfiError> {
        use matrix_sdk::ruma::events::recent_emoji::RecentEmojiEventContent;

        Ok(self
            .sdk
            .account()
            .account_data::<RecentEmojiEventContent>()
            .await
            .ffi()?
            .and_then(|raw| raw.deserialize().ok())
            .unwrap_or_else(|| RecentEmojiEventContent::new(Vec::new())))
    }

    /// Reads any global account data event's content as raw JSON.
    ///
    /// The content comes from the local store, so an event this account never
    /// received is absent rather than fetched. A write only reaches the store on
    /// the next sync, so a caller that reads right after writing keeps its own
    /// copy until then.
    pub async fn account_data(&self, event_type: String) -> Result<Option<String>, FfiError> {
        let event_type = GlobalAccountDataEventType::from(event_type.as_str());
        Ok(self
            .sdk
            .account()
            .account_data_raw(event_type)
            .await
            .ffi()?
            .map(|raw| raw.json().get().to_owned()))
    }

    /// Writes raw JSON content for a global account data event.
    pub async fn set_account_data(
        &self,
        event_type: String,
        content_json: String,
    ) -> Result<(), FfiError> {
        let event_type = GlobalAccountDataEventType::from(event_type.as_str());
        let content: Raw<AnyGlobalAccountDataEventContent> = Raw::from_json_string(content_json)
            .map_err(|e| ffi_err!("account data content is not valid JSON: {e}"))?;
        self.sdk
            .account()
            .set_account_data_raw(event_type, content)
            .await
            .ffi()?;
        Ok(())
    }

    /// Downloads a pack image as a thumbnail into the media cache.
    pub async fn pack_image_bytes(
        &self,
        mxc_url: String,
        width: u32,
        height: u32,
    ) -> Result<(String, Vec<u8>), FfiError> {
        use matrix_sdk::media::{MediaFormat, MediaRequestParameters, MediaThumbnailSettings};
        use matrix_sdk::ruma::OwnedMxcUri;
        use matrix_sdk::ruma::events::room::MediaSource;

        let uri = OwnedMxcUri::try_from(mxc_url.as_str())
            .map_err(|_| FfiError::Msg("invalid mxc uri".into()))?;

        let settings = MediaThumbnailSettings {
            animated: true,
            ..MediaThumbnailSettings::new(width.into(), height.into())
        };
        let request = MediaRequestParameters {
            source: MediaSource::Plain(uri.clone()),
            format: MediaFormat::Thumbnail(settings),
        };

        let data = self
            .sdk
            .media()
            .get_media_content(&request, true)
            .await
            .map_err(|e| FfiError::Msg(format!("media load failed: {e}")))?;

        let media_id = uri.media_id().unwrap_or("unknown");
        Ok((media_id.to_string(), data))
    }

    /// Send a pack image as a sticker. `info_json` is the pack's own `info`
    /// object, forwarded verbatim; it is never re-derived from a download, so
    /// the dimensions stay what the pack author declared.
    pub async fn send_sticker_mxc(
        &self,
        room_id: String,
        mxc_url: String,
        body: String,
        info_json: Option<String>,
        thread_root_event_id: Option<String>,
    ) -> Result<(), FfiError> {
        use matrix_sdk::ruma::events::{room::ImageInfo, sticker::StickerEventContent};

        let tl = match thread_root_event_id.as_deref().filter(|root| !root.is_empty()) {
            Some(root) => self.thread_timeline(&room_id, root).await,
            None => self.timeline(&room_id).await,
        }
        .ok_or_else(|| FfiError::Msg("timeline not found".into()))?;

        let uri = matrix_sdk::ruma::OwnedMxcUri::try_from(mxc_url.as_str())
            .map_err(|_| FfiError::Msg("invalid mxc uri".into()))?;

        let info = info_json
            .as_deref()
            .filter(|raw| !raw.trim().is_empty() && raw.trim() != "{}")
            .and_then(|raw| serde_json::from_str::<ImageInfo>(raw).ok())
            .unwrap_or_default();

        let content = StickerEventContent::new(body, info, uri);
        tl.send(content.into()).await.ffi().map(|_| ())
    }

    pub async fn ignored_users(&self) -> Result<Vec<String>, FfiError> {
        let raw_opt = self
            .sdk
            .account()
            .account_data::<IgnoredUserListEventContent>()
            .await
            .ffi()?;
        let Some(raw) = raw_opt else {
            return Ok(Vec::new());
        };
        let content = raw.deserialize().ffi()?;
        Ok(content
            .ignored_users
            .keys()
            .map(|u| u.to_string())
            .collect())
    }

    pub async fn is_user_ignored(&self, user_id: String) -> Result<bool, FfiError> {
        let uid = user_id
            .parse::<OwnedUserId>()
            .map_err(|_| FfiError::Msg("invalid user id".into()))?;
        Ok(self.sdk.is_user_ignored(uid.as_ref()).await)
    }

    pub async fn report_content(
        &self,
        room_id: String,
        event_id: String,
        _score: Option<i32>,
        reason: Option<String>,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        let eid = Self::parse_eid(&event_id)?;
        room.report_content(eid, reason).await.map(|_| ()).ffi()
    }

    pub async fn report_room(
        &self,
        room_id: String,
        reason: Option<String>,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        room.report_room(reason.unwrap_or_default())
            .await
            .map(|_| ())
            .ffi()
    }

    pub async fn search_users(
        &self,
        search_term: String,
        limit: u64,
    ) -> Result<Vec<DirectoryUser>, FfiError> {
        let resp = self.sdk.search_users(&search_term, limit).await.ffi()?;
        Ok(resp
            .results
            .into_iter()
            .map(|u| DirectoryUser {
                user_id: u.user_id.to_string(),
                display_name: u.display_name,
                avatar_url: u.avatar_url.map(|mxc| mxc.to_string()),
            })
            .collect())
    }

    fn profile_field_value<'a>(
        response: &'a ProfileResponse,
        name: &str,
    ) -> Option<&'a serde_json::Value> {
        response
            .iter()
            .find(|(field, _)| field.as_str() == name)
            .map(|(_, value)| value)
    }

    fn json_text(value: &serde_json::Value) -> Option<String> {
        value
            .as_str()
            .map(str::trim)
            .filter(|text| !text.is_empty())
            .map(ToOwned::to_owned)
    }

    fn profile_bio(response: &ProfileResponse) -> Option<String> {
        Self::profile_bio_text(response, Some("text/plain"))
            .or_else(|| Self::profile_bio_text(response, None))
    }

    fn profile_bio_html(response: &ProfileResponse) -> Option<String> {
        Self::profile_bio_text(response, Some("text/html"))
    }

    fn profile_bio_text(
        response: &ProfileResponse,
        mimetype: Option<&str>,
    ) -> Option<String> {
        ["m.biography", "gay.fomx.biography"]
            .into_iter()
            .filter_map(|name| Self::profile_field_value(response, name))
            .find_map(|value| {
                value
                    .get("m.text")?
                    .as_array()?
                    .iter()
                    .find(|entry| {
                        entry.get("mimetype").and_then(serde_json::Value::as_str) == mimetype
                    })
                    .and_then(|entry| entry.get("body"))
                    .and_then(Self::json_text)
            })
    }

    fn profile_pronouns(response: &ProfileResponse) -> Vec<String> {
        Self::profile_field_value(response, "io.fsky.nyx.pronouns")
            .and_then(serde_json::Value::as_array)
            .map(|sets| {
                sets.iter()
                    .filter_map(|set| set.get("summary").and_then(Self::json_text))
                    .map(|summary| {
                        summary
                            .chars()
                            .take(PROFILE_PRONOUN_SUMMARY_MAX_CHARS)
                            .collect()
                    })
                    .take(PROFILE_PRONOUNS_MAX)
                    .collect()
            })
            .unwrap_or_default()
    }

    fn profile_color_scheme(response: &ProfileResponse) -> Option<ProfileColorScheme> {
        let value = Self::profile_field_value(response, PROFILE_COLOR_SCHEME_FIELD)?;
        let color = value.get("color").and_then(Self::json_text)?;
        Some(ProfileColorScheme {
            color: normalize_hex_color(&color)?,
            brightness: value.get("brightness").and_then(Self::json_text),
        })
    }

    fn profile_status(response: &ProfileResponse) -> (Option<String>, Option<String>) {
        for name in ["org.matrix.msc4426.status", "m.status"] {
            if let Some(value) = Self::profile_field_value(response, name) {
                if let Some(text) = value.get("text").and_then(Self::json_text) {
                    let emoji = value.get("emoji").and_then(Self::json_text);
                    return (emoji, Some(text));
                }
            }
        }
        (
            None,
            Self::profile_field_value(response, "chat.commet.profile_status")
                .and_then(Self::json_text),
        )
    }

    pub async fn profile_card(&self, user_id: String) -> Result<ProfileCard, FfiError> {
        let uid = Self::parse_uid(&user_id)?;
        let profile = self.sdk.account().fetch_user_profile_of(&uid).await.ffi()?;
        let (status_emoji, status_text) = Self::profile_status(&profile);
        Ok(ProfileCard {
            user_id,
            pronouns: Self::profile_pronouns(&profile),
            bio: Self::profile_bio(&profile),
            bio_html: Self::profile_bio_html(&profile),
            status_emoji,
            status_text,
            banner_url: Self::profile_field_value(&profile, PROFILE_BANNER_FIELD)
                .and_then(|value| Self::json_text(&value)),
            color_scheme: Self::profile_color_scheme(&profile),
        })
    }

    pub async fn get_user_profile(&self, user_id: String) -> Result<DirectoryUser, FfiError> {
        use matrix_sdk::ruma::api::client::profile::{AvatarUrl, DisplayName};
        let uid = Self::parse_uid(&user_id)?;
        let profile = self.sdk.account().fetch_user_profile_of(&uid).await.ffi()?;
        let display_name = profile.get_static::<DisplayName>().ffi()?;
        let avatar_url = profile
            .get_static::<AvatarUrl>()
            .ffi()?
            .map(|mxc| mxc.to_string());
        Ok(DirectoryUser {
            user_id,
            display_name,
            avatar_url,
        })
    }

    pub async fn mutual_rooms(&self, user_id: String) -> Result<MutualRooms, FfiError> {
        use matrix_sdk::ruma::api::client::membership::get_mutual_rooms;

        let uid = Self::parse_uid(&user_id)?;
        let req = get_mutual_rooms::v1::Request::new(uid);
        let resp = self.sdk.send(req).await.ffi()?;
        Ok(MutualRooms {
            count: resp.count.into(),
            room_ids: resp.joined.iter().map(|r| r.to_string()).collect(),
        })
    }

    pub async fn public_rooms(
        &self,
        server: Option<String>,
        search: Option<String>,
        limit: u32,
        since: Option<String>,
        room_type_filter: Option<String>,
    ) -> Result<PublicRoomsPage, FfiError> {
        let server_name: Option<OwnedServerName> = server
            .map(|s| OwnedServerName::try_from(s).ffi())
            .transpose()?;

        let spaces_only = room_type_filter.as_deref() == Some("spaces");
        let room_types = match room_type_filter.as_deref() {
            Some("rooms") => Some(vec![RoomTypeFilter::Default]),
            Some("spaces") => Some(vec![RoomTypeFilter::Space]),
            _ => None,
        };

        let map_chunk = |r: PublicRoomsChunk| PublicRoom {
            room_id: r.room_id.to_string(),
            name: r.name,
            topic: r.topic,
            alias: r.canonical_alias.map(|a| a.to_string()),
            avatar_url: r.avatar_url.map(|mxc| mxc.to_string()),
            member_count: r.num_joined_members.into(),
            is_space: spaces_only || matches!(r.room_type, Some(RoomType::Space)),
            world_readable: r.world_readable,
            guest_can_join: r.guest_can_join,
        };

        let term = search.filter(|s| !s.trim().is_empty());
        if term.is_some() || room_types.is_some() {
            let mut req = get_public_rooms_filtered::v3::Request::new();
            let mut f = Filter::new();
            f.generic_search_term = term;
            if let Some(room_types) = room_types {
                f.room_types = room_types;
            }
            req.filter = f;
            if let Some(s) = since.as_deref() {
                req.since = Some(s.to_owned());
            }
            if limit > 0 {
                req.limit = Some(limit.into());
            }
            if let Some(ref sn) = server_name {
                req.server = Some(sn.clone());
            }
            let resp = self.sdk.public_rooms_filtered(req).await.ffi()?;
            Ok(PublicRoomsPage {
                rooms: resp.chunk.into_iter().map(map_chunk).collect(),
                next_batch: resp.next_batch,
                prev_batch: resp.prev_batch,
            })
        } else {
            let resp = self
                .sdk
                .public_rooms(Some(limit), since.as_deref(), server_name.as_deref())
                .await
                .ffi()?;
            Ok(PublicRoomsPage {
                rooms: resp.chunk.into_iter().map(map_chunk).collect(),
                next_batch: resp.next_batch,
                prev_batch: resp.prev_batch,
            })
        }
    }

    pub async fn join_by_id_or_alias(
        &self,
        id_or_alias: String,
        via: Vec<String>,
    ) -> Result<(), FfiError> {
        let target = OwnedRoomOrAliasId::try_from(id_or_alias).ffi()?;
        let via = Self::parse_via_servers(via)?;
        self.sdk
            .join_room_by_id_or_alias(&target, &via)
            .await
            .map_err(FfiError::from)?;
        Ok(())
    }

    pub async fn room_preview(
        &self,
        id_or_alias: String,
        via: Vec<String>,
    ) -> Result<RoomPreview, FfiError> {
        let target = OwnedRoomOrAliasId::try_from(id_or_alias).ffi()?;
        let via = Self::parse_via_servers(via)?;
        let preview = self.sdk.get_room_preview(&target, via).await.ffi()?;
        let preview_heroes = match self.sdk.get_room(&preview.room_id) {
            Some(room)
                if matches!(room.state(), RoomState::Joined | RoomState::Banned) =>
            {
                Some(room.heroes().await)
            }
            _ => preview.heroes,
        };
        let join_rule = preview.join_rule.map(|rule| match rule {
            JoinRuleSummary::Public => RoomJoinRule::Public,
            JoinRuleSummary::Invite => RoomJoinRule::Invite,
            JoinRuleSummary::Knock => RoomJoinRule::Knock,
            JoinRuleSummary::Restricted(_) => RoomJoinRule::Restricted,
            JoinRuleSummary::KnockRestricted(_) => RoomJoinRule::KnockRestricted,
            JoinRuleSummary::Private => RoomJoinRule::Invite,
            JoinRuleSummary::_Custom(_) | _ => RoomJoinRule::Invite,
        });
        let membership = preview.state.map(|state| match state {
            RoomState::Joined => RoomPreviewMembership::Joined,
            RoomState::Invited => RoomPreviewMembership::Invited,
            RoomState::Knocked => RoomPreviewMembership::Knocked,
            RoomState::Left => RoomPreviewMembership::Left,
            RoomState::Banned => RoomPreviewMembership::Banned,
        });
        Ok(RoomPreview {
            room_id: preview.room_id.to_string(),
            canonical_alias: preview.canonical_alias.map(|a| a.to_string()),
            name: preview.name,
            topic: preview.topic,
            avatar_url: preview.avatar_url.map(|m| m.to_string()),
            member_count: preview.num_joined_members,
            world_readable: preview.is_world_readable,
            join_rule,
            membership,
            heroes: preview_heroes
                .unwrap_or_default()
                .into_iter()
                .map(ffi_hero_info)
                .collect(),
        })
    }

    pub async fn fetch_room_heroes(
        &self,
        room_ids: Vec<String>,
    ) -> Result<HashMap<String, Vec<RoomHeroInfo>>, FfiError> {
        let fetches = room_ids.into_iter().filter_map(|id| {
            let room_id = OwnedRoomId::try_from(id).ok()?;
            self.sdk.get_room(&room_id)
        }).map(|room| async move {
            if !matches!(room.state(), RoomState::Joined | RoomState::Banned) {
                return None;
            }
            let heroes = room.heroes().await;
            if heroes.is_empty() {
                return None;
            }
            let room_id = room.room_id().to_string();
            Some((room_id, heroes.into_iter().map(ffi_hero_info).collect()))
        });
        Ok(futures_util::future::join_all(fetches).await.into_iter().flatten().collect())
    }

    /// Servers that can vouch for the local user when knocking on a
    /// knock-restricted room: the servers of every space we are joined to or
    /// invited to. A knock-restricted room is only approvable through one of
    /// those spaces, so this is what the homeserver checks `via` against.
    fn knock_via_servers(&self) -> Vec<OwnedServerName> {
        let mut servers: Vec<OwnedServerName> = Vec::new();
        for room in self.sdk.rooms() {
            if !matches!(room.state(), RoomState::Joined | RoomState::Invited) {
                continue;
            }
            if !room.is_space() {
                continue;
            }
            if let Some(server) = room.room_id().server_name() {
                let server = server.to_owned();
                if !servers.contains(&server) {
                    servers.push(server);
                }
            }
        }
        servers
    }

    pub async fn knock(&self, id_or_alias: String, via: Vec<String>) -> Result<(), FfiError> {
        let target = OwnedRoomOrAliasId::try_from(id_or_alias.as_str())
            .map_err(|_| FfiError::Msg("invalid room id or alias".into()))?;
        let via = if via.is_empty() {
            self.knock_via_servers()
        } else {
            Self::parse_via_servers(via)?
        };
        self.sdk
            .knock(target, None, via)
            .await
            .map_err(FfiError::from)
            .map(|_| ())
    }

    pub async fn resolve_room_id(&self, id_or_alias: String) -> Result<Option<String>, FfiError> {
        if id_or_alias.starts_with('!') {
            return Ok(Some(id_or_alias));
        }
        if id_or_alias.starts_with('#') {
            let alias = OwnedRoomAliasId::try_from(id_or_alias.as_str())
                .map_err(|_| FfiError::Msg("invalid room alias".into()))?;
            let resp = self.sdk.resolve_room_alias(&alias).await.ffi()?;
            return Ok(Some(resp.room_id.to_string()));
        }
        Ok(None)
    }

    pub async fn ensure_dm(&self, user_id: String) -> Result<String, FfiError> {
        let uid = Self::parse_uid(&user_id)?;
        if let Some(room) = self.sdk.get_dm_room(&uid) {
            return Ok(room.room_id().to_string());
        }
        let room = self.sdk.create_dm(&uid).await.map_err(FfiError::from)?;
        Ok(room.room_id().to_string())
    }

    pub async fn create_room(
        &self,
        name: Option<String>,
        topic: Option<String>,
        invitees: Vec<String>,
        is_public: bool,
        room_alias: Option<String>,
    ) -> Result<String, FfiError> {
        use matrix_sdk::ruma::api::client::room::{Visibility, create_room::v3 as cr};
        let mut req = cr::Request::new();
        req.visibility = if is_public {
            Visibility::Public
        } else {
            Visibility::Private
        };
        req.preset = Some(if is_public {
            cr::RoomPreset::PublicChat
        } else {
            cr::RoomPreset::PrivateChat
        });
        if let Some(n) = &name {
            req.name = Some(n.clone());
        }
        if let Some(t) = &topic {
            req.topic = Some(t.clone());
        }
        if let Some(alias) = &room_alias {
            let normalized = if alias.starts_with('#') {
                alias.trim_start_matches('#')
            } else {
                alias
            }
            .split(':')
            .next()
            .unwrap_or(alias)
            .to_string();
            if !normalized.is_empty() {
                req.room_alias_name = Some(normalized);
            }
        }
        if !invitees.is_empty() {
            req.invite = invitees
                .into_iter()
                .map(|u| u.parse())
                .collect::<Result<Vec<_>, _>>()
                .map_err(|e: matrix_sdk::ruma::IdParseError| FfiError::Msg(e.to_string()))?;
        }
        let resp = self.sdk.send(req).await.map_err(FfiError::from)?;
        Ok(resp.room_id.to_string())
    }

    pub async fn create_space(
        &self,
        name: String,
        topic: Option<String>,
        is_public: bool,
        invitees: Vec<String>,
    ) -> Result<String, FfiError> {
        use matrix_sdk::ruma::{
            api::client::room::{Visibility, create_room::v3 as cr},
            serde::Raw,
        };
        let mut req = cr::Request::new();
        let mut cc = cr::CreationContent::new();
        cc.room_type = Some(RoomType::Space);
        req.creation_content = Some(Raw::new(&cc).ffi()?);
        req.name = Some(name);
        req.topic = topic;
        req.visibility = if is_public {
            Visibility::Public
        } else {
            Visibility::Private
        };
        req.preset = Some(if is_public {
            cr::RoomPreset::PublicChat
        } else {
            cr::RoomPreset::PrivateChat
        });
        if !invitees.is_empty() {
            req.invite = invitees
                .into_iter()
                .map(|u| u.parse())
                .collect::<Result<Vec<_>, _>>()
                .map_err(|e: matrix_sdk::ruma::IdParseError| FfiError::Msg(e.to_string()))?;
        }
        let resp = self.sdk.send(req).await.map_err(FfiError::from)?;
        Ok(resp.room_id.to_string())
    }

    pub async fn room_aliases(&self, room_id: String) -> Vec<String> {
        let Ok(rid) = OwnedRoomId::try_from(room_id) else {
            return vec![];
        };
        let Some(room) = self.sdk.get_room(&rid) else {
            return vec![];
        };
        let mut aliases = Vec::new();
        if let Some(c) = room.canonical_alias() {
            aliases.push(c.to_string());
        }
        for alt in room.alt_aliases() {
            let s = alt.to_string();
            if !aliases.contains(&s) {
                aliases.push(s);
            }
        }
        aliases
    }

    pub async fn publish_room_alias(
        &self,
        room_id: String,
        alias: String,
    ) -> Result<bool, FfiError> {
        let room = self.require_room(&room_id)?;
        let alias_id = OwnedRoomAliasId::try_from(alias).ffi()?;
        room.privacy_settings()
            .publish_room_alias_in_room_directory(alias_id.as_ref())
            .await
            .ffi()
    }

    pub async fn unpublish_room_alias(
        &self,
        room_id: String,
        alias: String,
    ) -> Result<bool, FfiError> {
        let room = self.require_room(&room_id)?;
        let alias_id = OwnedRoomAliasId::try_from(alias).ffi()?;
        room.privacy_settings()
            .remove_room_alias_from_room_directory(alias_id.as_ref())
            .await
            .ffi()
    }

    pub async fn set_room_canonical_alias(
        &self,
        room_id: String,
        alias: Option<String>,
        alt_aliases: Vec<String>,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        let alias_opt = alias
            .map(|a| OwnedRoomAliasId::try_from(a).ffi())
            .transpose()?;
        let alts: Vec<OwnedRoomAliasId> = alt_aliases
            .into_iter()
            .map(|s| OwnedRoomAliasId::try_from(s).ffi())
            .collect::<Result<_, _>>()?;
        room.privacy_settings()
            .update_canonical_alias(alias_opt, alts)
            .await
            .ffi()
    }

    pub async fn set_room_directory_visibility(
        &self,
        room_id: String,
        visibility: RoomDirectoryVisibility,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        let vs = match visibility {
            RoomDirectoryVisibility::Public => Visibility::Public,
            RoomDirectoryVisibility::Private => Visibility::Private,
        };
        room.privacy_settings()
            .update_room_visibility(vs)
            .await
            .ffi()
    }

    pub async fn room_directory_visibility(
        &self,
        room_id: String,
    ) -> Result<RoomDirectoryVisibility, FfiError> {
        let room = self.require_room(&room_id)?;
        let vis = room.privacy_settings().get_room_visibility().await.ffi()?;
        Ok(match vis {
            Visibility::Public => RoomDirectoryVisibility::Public,
            _ => RoomDirectoryVisibility::Private,
        })
    }

    pub async fn room_join_rule(&self, room_id: String) -> Result<RoomJoinRule, FfiError> {
        use matrix_sdk::ruma::events::room::join_rules::JoinRule;
        let room = self.require_room(&room_id)?;
        Ok(match room.join_rule() {
            Some(JoinRule::Public) => RoomJoinRule::Public,
            Some(JoinRule::Invite) => RoomJoinRule::Invite,
            Some(JoinRule::Knock) => RoomJoinRule::Knock,
            Some(JoinRule::Restricted(_)) => RoomJoinRule::Restricted,
            Some(JoinRule::KnockRestricted(_)) => RoomJoinRule::KnockRestricted,
            _ => RoomJoinRule::Invite,
        })
    }

    pub async fn set_room_join_rule(
        &self,
        room_id: String,
        rule: RoomJoinRule,
        allowed_room_ids: Vec<String>,
    ) -> Result<(), FfiError> {
        use matrix_sdk::ruma::events::room::join_rules::{AllowRule, JoinRule, Restricted};
        let room = self.require_room(&room_id)?;
        let allow: Vec<AllowRule> = allowed_room_ids
            .into_iter()
            .filter_map(|id| OwnedRoomId::try_from(id).ok())
            .map(AllowRule::room_membership)
            .collect();
        let jr = match rule {
            RoomJoinRule::Public => JoinRule::Public,
            RoomJoinRule::Invite => JoinRule::Invite,
            RoomJoinRule::Knock => JoinRule::Knock,
            RoomJoinRule::Restricted => JoinRule::Restricted(Restricted::new(allow)),
            RoomJoinRule::KnockRestricted => JoinRule::KnockRestricted(Restricted::new(allow)),
        };
        room.privacy_settings().update_join_rule(jr).await.ffi()
    }

    pub async fn room_join_rule_allow_list(
        &self,
        room_id: String,
    ) -> Result<Vec<String>, FfiError> {
        use matrix_sdk::ruma::events::room::join_rules::JoinRule;
        let room = self.require_room(&room_id)?;
        let allow = match room.join_rule() {
            Some(JoinRule::Restricted(r)) | Some(JoinRule::KnockRestricted(r)) => r
                .allow
                .iter()
                .filter_map(|rule| match rule {
                    matrix_sdk::ruma::events::room::join_rules::AllowRule::RoomMembership(
                        membership,
                    ) => Some(membership.room_id.to_string()),
                    _ => None,
                })
                .collect(),
            _ => Vec::new(),
        };
        Ok(allow)
    }

    pub async fn room_history_visibility(
        &self,
        room_id: String,
    ) -> Result<RoomHistoryVisibility, FfiError> {
        use matrix_sdk::ruma::events::room::history_visibility::HistoryVisibility;
        let room = self.require_room(&room_id)?;
        Ok(match room.history_visibility_or_default() {
            HistoryVisibility::Invited => RoomHistoryVisibility::Invited,
            HistoryVisibility::Joined => RoomHistoryVisibility::Joined,
            HistoryVisibility::Shared => RoomHistoryVisibility::Shared,
            HistoryVisibility::WorldReadable => RoomHistoryVisibility::WorldReadable,
            _ => RoomHistoryVisibility::Joined,
        })
    }

    pub async fn set_room_history_visibility(
        &self,
        room_id: String,
        visibility: RoomHistoryVisibility,
    ) -> Result<(), FfiError> {
        use matrix_sdk::ruma::events::room::history_visibility::HistoryVisibility;
        let room = self.require_room(&room_id)?;
        let vis = match visibility {
            RoomHistoryVisibility::Invited => HistoryVisibility::Invited,
            RoomHistoryVisibility::Joined => HistoryVisibility::Joined,
            RoomHistoryVisibility::Shared => HistoryVisibility::Shared,
            RoomHistoryVisibility::WorldReadable => HistoryVisibility::WorldReadable,
        };
        room.privacy_settings()
            .update_room_history_visibility(vis)
            .await
            .ffi()
    }

    pub async fn upgrade_room(
        &self,
        room_id: String,
        new_version: String,
    ) -> Result<String, FfiError> {
        let rid = Self::parse_rid(&room_id)?;
        let version = RoomVersionId::try_from(new_version.as_str()).ffi()?;
        let req = upgrade_room_v3::Request::new(rid, version);
        let resp = self.sdk.send(req).await.ffi()?;
        Ok(resp.replacement_room.to_string())
    }

    pub async fn room_upgrade_links(&self, room_id: String) -> Option<RoomUpgradeLinks> {
        let rid = OwnedRoomId::try_from(room_id).ok()?;
        let room = self.sdk.get_room(&rid)?;
        Some(RoomUpgradeLinks {
            is_tombstoned: room.is_tombstoned(),
            successor: room.successor_room().map(Into::into),
            predecessor: room.predecessor_room().map(Into::into),
        })
    }

    pub async fn room_successor(
        &self,
        room_id: String,
    ) -> Result<Option<SuccessorRoomInfo>, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        Ok(room.successor_room().map(Into::into))
    }

    pub async fn room_predecessor(
        &self,
        room_id: String,
    ) -> Result<Option<PredecessorRoomInfo>, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        Ok(room.predecessor_room().map(Into::into))
    }

    pub async fn send_poll_start(
        &self,
        room_id: String,
        def: PollDefinition,
    ) -> Result<String, FfiError> {
        let content = build_unstable_poll_content(&def)?;
        let any = AnyMessageLikeEventContent::UnstablePollStart(content.into());
        let Some(tl) = self.timeline(&room_id).await else {
            return Err(FfiError::Msg("timeline not found".into()));
        };
        tl.send(any).await.ffi()?;
        Ok(String::new())
    }

    pub async fn send_poll_response(
        &self,
        room_id: String,
        poll_event_id: String,
        answers: Vec<String>,
    ) -> Result<(), FfiError> {
        let eid = Self::parse_eid(&poll_event_id)?;
        let content = UnstablePollResponseEventContent::new(answers, eid.to_owned());
        let Some(tl) = self.timeline(&room_id).await else {
            return Err(FfiError::Msg("timeline not found".into()));
        };
        tl.send(AnyMessageLikeEventContent::UnstablePollResponse(content))
            .await
            .ffi()
            .map(|_| ())
    }

    pub async fn send_poll_end(
        &self,
        room_id: String,
        poll_event_id: String,
    ) -> Result<(), FfiError> {
        let eid = Self::parse_eid(&poll_event_id)?;
        let end = UnstablePollEndEventContent::new("Poll ended", eid);
        let Some(tl) = self.timeline(&room_id).await else {
            return Err(FfiError::Msg("timeline not found".into()));
        };
        tl.send(AnyMessageLikeEventContent::UnstablePollEnd(end))
            .await
            .ffi()
            .map(|_| ())
    }

    pub async fn set_presence(
        &self,
        state: Presence,
        status_msg: Option<String>,
    ) -> Result<(), FfiError> {
        let me = self.sdk.user_id().or_ffi("No logged-in user")?;
        let presence = match state {
            Presence::Online => PresenceState::Online,
            Presence::Offline => PresenceState::Offline,
            Presence::Unavailable => PresenceState::Unavailable,
        };
        let mut req = set_presence_v3::Request::new(me.to_owned(), presence);
        req.status_msg = status_msg;
        self.sdk
            .send(req)
            .await
            .map(|_: set_presence_v3::Response| ())
            .ffi()
    }

    /// Sends no request, so the server-side `status_msg` is left alone.
    pub async fn apply_sync_presence(&self, state: Presence) {
        let presence = match state {
            Presence::Online => PresenceState::Online,
            Presence::Offline => PresenceState::Offline,
            Presence::Unavailable => PresenceState::Unavailable,
        };
        let _ = self.sdk.set_presence(presence, None, false);
    }

    /// `None` means the account never set one, which is not the same as `On`.
    pub async fn media_preview_config(&self) -> Result<Option<MediaPreviewMode>, FfiError> {
        Ok(self
            .read_media_preview_config()
            .await?
            .map(|content| media_preview_mode(content.media_previews.as_ref())))
    }

    async fn read_media_preview_config(
        &self,
    ) -> Result<
        Option<matrix_sdk::ruma::events::media_preview_config::MediaPreviewConfigEventContent>,
        FfiError,
    > {
        use matrix_sdk::ruma::events::media_preview_config::{
            MediaPreviewConfigEventContent, UnstableMediaPreviewConfigEventContent,
        };

        let account = self.sdk.account();

        let mut content = account
            .account_data::<UnstableMediaPreviewConfigEventContent>()
            .await
            .ffi()?
            .and_then(|raw| raw.deserialize().ok())
            .map(|content| content.0);
        if content.is_none() {
            content = account
                .account_data::<MediaPreviewConfigEventContent>()
                .await
                .ffi()?
                .and_then(|raw| raw.deserialize().ok());
        }

        Ok(content)
    }

    /// Read-modify-write so a choice made in another client survives. The unstable type is
    /// the one other clients currently read.
    pub async fn set_media_preview_config(
        &self,
        previews: MediaPreviewMode,
    ) -> Result<(), FfiError> {
        use matrix_sdk::ruma::events::media_preview_config::{
            MediaPreviews, UnstableMediaPreviewConfigEventContent,
        };

        let previews = match previews {
            MediaPreviewMode::On => MediaPreviews::On,
            MediaPreviewMode::Private => MediaPreviews::Private,
            MediaPreviewMode::Off => MediaPreviews::Off,
        };

        let existing = self.read_media_preview_config().await?.unwrap_or_default();
        let content: UnstableMediaPreviewConfigEventContent =
            existing.media_previews(Some(previews)).into();

        self.sdk.account().set_account_data(content).await.ffi()?;
        Ok(())
    }

    pub async fn get_link_preview(&self, url: String) -> Result<Option<LinkPreview>, FfiError> {
        let parsed = matrix_sdk::reqwest::Url::parse(&url).ffi()?;
        if !matches!(parsed.scheme(), "http" | "https") {
            return Err(ffi_err!("unsupported URL scheme: {}", parsed.scheme()));
        }

        let data = self.sdk.media().get_media_preview(&url, None).await.ffi()?;
        Ok(data.and_then(|raw| parse_link_preview(&url, raw.get())))
    }

    pub async fn get_presence(&self, user_id: String) -> Result<PresenceInfo, FfiError> {
        let uid = Self::parse_uid(&user_id)?;
        let req = get_presence_v3::Request::new(uid);
        let resp = self.sdk.send(req).await.ffi()?;
        let presence = match resp.presence {
            PresenceState::Online => Presence::Online,
            PresenceState::Offline => Presence::Offline,
            PresenceState::Unavailable => Presence::Unavailable,
            _ => Presence::Offline,
        };
        Ok(PresenceInfo {
            presence,
            status_msg: resp.status_msg,
        })
    }

    pub async fn is_space(&self, room_id: String) -> Result<bool, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let room = self
            .sdk
            .get_room(&rid)
            .ok_or_else(|| FfiError::Msg("room not found".into()))?;
        Ok(room.is_space())
    }

    pub async fn my_spaces(&self) -> Vec<SpaceInfo> {
        let mut out = Vec::new();
        for room in self.sdk.joined_space_rooms() {
            let rid = room.room_id().to_owned();
            let name = room
                .display_name()
                .await
                .map(|d| d.to_string())
                .unwrap_or_else(|_| rid.to_string());
            out.push(SpaceInfo {
                room_id: rid.to_string(),
                name,
                topic: room.topic(),
                topic_html: room_topic_html(&room).await,
                member_count: human_member_count(&room, room.joined_members_count()),
                is_encrypted: matches!(room.encryption_state(), EncryptionState::Encrypted),
                is_public: room.is_public().unwrap_or(false),
                avatar_url: room.avatar_url().map(|mxc| mxc.to_string()),
                canonical_alias: room.canonical_alias().map(|a| a.to_string()),
            });
        }
        out
    }

    pub async fn space_unread_counts(&self) -> Vec<SpaceUnread> {
        self.space_service.top_level_joined_spaces().await;

        let spaces: HashSet<OwnedRoomId> = self
            .sdk
            .joined_space_rooms()
            .iter()
            .map(|room| room.room_id().to_owned())
            .collect();

        let mut counts: HashMap<OwnedRoomId, SpaceUnread> = HashMap::new();

        for room in self.sdk.joined_rooms() {
            let (thread_messages, thread_notifications, _) =
                Self::room_thread_unread_totals(&room).await;
            let server_counts = room.unread_notification_counts();
            let messages = room.num_unread_messages() + thread_messages;
            let notifications = (room.num_unread_notifications() + thread_notifications)
                .max(server_counts.notification_count);
            if messages == 0 && notifications == 0 {
                continue;
            }

            let mut seen = HashSet::new();
            let mut queue = vec![room.room_id().to_owned()];
            while let Some(id) = queue.pop() {
                if !seen.insert(id.clone()) {
                    continue;
                }
                if spaces.contains(&id) {
                    let entry = counts.entry(id.clone()).or_insert_with(|| SpaceUnread {
                        space_id: id.to_string(),
                        unread_messages: 0,
                        unread_notifications: 0,
                    });
                    entry.unread_messages += messages;
                    entry.unread_notifications += notifications;
                }
                queue.extend(self.space_service.joined_parent_ids_of_child(&id).await);
            }
        }

        counts.into_values().collect()
    }

    pub async fn space_add_child(
        &self,
        space_id: String,
        child_room_id: String,
        order: Option<String>,
        suggested: Option<bool>,
    ) -> Result<(), FfiError> {
        use matrix_sdk::ruma::events::{StateEventType, space::parent::SpaceParentEventContent};

        let rid_space = Self::parse_rid(&space_id)?;
        let rid_child = Self::parse_rid(&child_room_id)?;
        let space = self.sdk.get_room(&rid_space).or_ffi("space not found")?;

        // A room we just created is not in the store until the next sync sees it.
        let child = timeout_compat(Duration::from_secs(10), async {
            loop {
                if let Some(room) = self.sdk.get_room(&rid_child) {
                    return Some(room);
                }
                matrix_sdk::sleep::sleep(Duration::from_millis(250)).await;
            }
        })
        .await
        .ok()
        .flatten()
        .or_ffi("room is not known to the client yet, it may still be syncing")?;

        let mut content = SpaceChildEventContent::new(child.route().await.ffi()?);
        if let Some(o) = order {
            let ord = <&SpaceChildOrder>::try_from(o.as_str())
                .map_err(|e| FfiError::Msg(format!("Invalid order string: {}", e)))?
                .to_owned();
            content.order = Some(ord);
        }
        content.suggested = suggested.unwrap_or(false);
        let space_route = space.route().await.ffi()?;
        space
            .send_state_event_for_key(&rid_child, content)
            .await
            .ffi()?;

        // The spec asks for both directions so the relationship is discoverable from either room.
        if let Some(user_id) = self.sdk.user_id() {
            let child_power_levels = child.power_levels_or_default().await;
            if child_power_levels.user_can_send_state(user_id, StateEventType::SpaceParent) {
                child
                    .send_state_event_for_key(&rid_space, SpaceParentEventContent::new(space_route))
                    .await
                    .ffi()?;
            }
        }
        Ok(())
    }

    // Delegates to the SDK's SpaceService graph, which unions m.space.parent and m.space.child
    // edges across joined spaces and strips cycles. The graph is otherwise only refreshed by a
    // background task on syncs that carry room updates, so it is still empty right after login;
    // top_level_joined_spaces() recomputes it on demand before the lookup.
    pub async fn room_parent_spaces(
        &self,
        room_id: String,
    ) -> Result<Vec<SpaceParentInfo>, FfiError> {
        let rid = Self::parse_rid(&room_id)?;
        self.space_service.top_level_joined_spaces().await;

        let mut out = Vec::new();
        for space in self
            .space_service
            .joined_parents_of_child(rid.as_ref())
            .await
        {
            let room = self.sdk.get_room(&space.room_id);
            out.push(SpaceParentInfo {
                space_id: space.room_id.to_string(),
                name: space.name.map(|n| n.to_string()),
                avatar_url: room
                    .as_ref()
                    .and_then(|room| room.avatar_url())
                    .map(|m| m.to_string()),
            });
        }
        Ok(out)
    }

    pub async fn space_remove_child(
        &self,
        space_id: String,
        child_room_id: String,
    ) -> Result<(), FfiError> {
        let rid_space = Self::parse_rid(&space_id)?;
        let room = self.sdk.get_room(&rid_space).or_ffi("space not found")?;
        room.send_state_event_raw(
            "m.space.child",
            child_room_id.as_str(),
            serde_json::json!({}),
        )
        .await
        .map(|_| ())
        .ffi()
    }

    pub async fn space_hierarchy(
        &self,
        space_id: String,
        from: Option<String>,
        limit: u32,
        max_depth: Option<u32>,
        suggested_only: bool,
    ) -> Result<SpaceHierarchyPage, FfiError> {
        use matrix_sdk::ruma::api::client::space::get_hierarchy::v1 as sh;
        let rid = Self::parse_rid(&space_id)?;
        let mut req = sh::Request::new(rid.clone());
        req.from = from;
        if limit > 0 {
            req.limit = Some(limit.into());
        }
        req.max_depth = max_depth.map(Into::into);
        req.suggested_only = suggested_only;
        let resp = self.sdk.send(req).await.ffi()?;

        let mut suggested: HashMap<String, bool> = HashMap::new();
        let mut via_by_child: HashMap<String, Vec<String>> = HashMap::new();
        for chunk in &resp.rooms {
            if chunk.summary.room_id != rid {
                continue;
            }
            for raw in &chunk.children_state {
                if let Ok(child) = raw.deserialize() {
                    let room_id = child.state_key.to_string();
                    suggested.insert(room_id.clone(), child.content.suggested);
                    via_by_child.insert(
                        room_id,
                        child.content.via.iter().map(ToString::to_string).collect(),
                    );
                }
            }
        }

        if let Some(space) = self.sdk.get_room(&rid) {
            if let Ok(events) = space
                .get_state_events_static::<SpaceChildEventContent>()
                .await
            {
                for raw in events {
                    if let Ok(SyncOrStrippedState::Sync(event)) = raw.deserialize() {
                        if let Some(event) = event.as_original() {
                            let room_id = event.state_key.to_string();
                            suggested.insert(room_id.clone(), event.content.suggested);
                            via_by_child.insert(
                                room_id,
                                event.content.via.iter().map(ToString::to_string).collect(),
                            );
                        }
                    }
                }
            }
        }

        let mut children = Vec::new();
        for chunk in resp.rooms {
            if chunk.summary.room_id == rid {
                continue;
            }
            let s = chunk.summary;
            let is_space = matches!(s.room_type, Some(RoomType::Space));
            let room = self.sdk.get_room(&s.room_id);
            let is_upgraded = match room.as_ref() {
                Some(room) => room
                    .get_state_event_static::<RoomTombstoneEventContent>()
                    .await
                    .ok()
                    .flatten()
                    .is_some(),
                None => false,
            };
            if is_upgraded {
                continue;
            }
            let membership = room.as_ref().map(room_list_membership);
            let section_tag = match &room {
                Some(room) => self.room_section_tag(room).await,
                None => None,
            };
            children.push(SpaceChildInfo {
                room_id: s.room_id.to_string(),
                name: s.name,
                topic: s.topic,
                alias: s.canonical_alias.map(|a| a.to_string()),
                avatar_url: s.avatar_url.map(|m| m.to_string()),
                is_space,
                member_count: s.num_joined_members.into(),
                world_readable: s.world_readable,
                guest_can_join: s.guest_can_join,
                suggested: suggested.get(s.room_id.as_str()).copied().unwrap_or(false),
                via: via_by_child.get(s.room_id.as_str()).cloned().unwrap_or_default(),
                membership,
                section_tag,
            });
        }
        Ok(SpaceHierarchyPage {
            children,
            next_batch: resp.next_batch,
        })
    }

    async fn room_section_tag(&self, room: &Room) -> Option<String> {
        let tags = room.tags().await.ok().flatten()?;
        tags.keys()
            .map(|tag| tag.to_string())
            .find(|tag| crate::sections::is_section_tag(tag))
    }

    pub async fn list_sections(&self) -> Result<Vec<SpaceSection>, FfiError> {
        Ok(crate::sections::sections(&self.read_sections().await?))
    }

    pub async fn create_section(
        &self,
        name: String,
        space_id: String,
    ) -> Result<SpaceSection, FfiError> {
        let section = SpaceSection {
            tag: crate::sections::new_tag(),
            name,
            space_id: Some(space_id),
        };
        let mut settings = self.read_sections().await?;
        crate::sections::insert(&mut settings, &section).map_err(FfiError::Msg)?;
        self.write_sections(&settings).await?;
        Ok(section)
    }

    pub async fn rename_section(&self, tag: String, name: String) -> Result<(), FfiError> {
        let mut settings = self.read_sections().await?;
        crate::sections::rename(&mut settings, &tag, &name).map_err(FfiError::Msg)?;
        self.write_sections(&settings).await
    }

    pub async fn move_section(&self, tag: String, index: u32) -> Result<(), FfiError> {
        let mut settings = self.read_sections().await?;
        crate::sections::move_section(&mut settings, &tag, index as usize)
            .map_err(FfiError::Msg)?;
        self.write_sections(&settings).await
    }

    pub async fn delete_section(&self, tag: String) -> Result<(), FfiError> {
        let mut settings = self.read_sections().await?;
        crate::sections::remove(&mut settings, &tag).map_err(FfiError::Msg)?;
        self.write_sections(&settings).await?;

        for room in self.sdk.joined_rooms() {
            let tagged = room
                .tags()
                .await
                .ok()
                .flatten()
                .is_some_and(|tags| tags.keys().any(|name| name.to_string() == tag));
            if tagged {
                room.remove_tag(tag.as_str().into()).await.ffi()?;
            }
        }
        Ok(())
    }

    pub async fn set_room_section(
        &self,
        room_id: String,
        tag: Option<String>,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        let tag_name = match tag.as_deref() {
            Some(name) => {
                if !crate::sections::is_section_tag(name) {
                    return Err(FfiError::Msg("not a section tag".into()));
                }
                Some(name.into())
            }
            None => None,
        };

        let existing = room.tags().await.ok().flatten().unwrap_or_default();
        let stale: Vec<String> = existing
            .keys()
            .map(|name| name.to_string())
            .filter(|name| crate::sections::is_section_tag(name) && Some(name) != tag_name.as_ref())
            .collect();

        for name in stale {
            room.remove_tag(name.into()).await.ffi()?;
        }

        if let Some(name) = tag_name {
            let wanted = crate::sections::is_section_tag(&name);
            let already = existing.keys().any(|tag| tag.as_ref() == name);
            if wanted && !already {
                let name: matrix_sdk::ruma::events::tag::TagName = name.into();
                room.set_tag(name, matrix_sdk::ruma::events::tag::TagInfo::new())
                    .await
                    .ffi()?;
            }
        }
        Ok(())
    }

    async fn read_sections(&self) -> Result<crate::sections::WebSettings, FfiError> {
        let raw = self
            .sdk
            .account()
            .account_data::<crate::sections::WebSettings>()
            .await
            .ffi()?;
        match raw {
            None => Ok(crate::sections::WebSettings::default()),
            Some(raw) => raw.deserialize().map_err(|e| {
                FfiError::Msg(format!(
                    "room list settings are malformed, refusing to overwrite: {e}"
                ))
            }),
        }
    }

    async fn write_sections(
        &self,
        settings: &crate::sections::WebSettings,
    ) -> Result<(), FfiError> {
        self.sdk
            .account()
            .set_account_data(settings.clone())
            .await
            .ffi()?;
        Ok(())
    }

    pub async fn space_invite_user(
        &self,
        space_id: String,
        user_id: String,
    ) -> Result<(), FfiError> {
        let room = self
            .room(&space_id)
            .ok_or_else(|| FfiError::Msg("space not found".into()))?;
        let uid = OwnedUserId::try_from(user_id.as_str())
            .map_err(|_| FfiError::Msg("invalid user id".into()))?;
        map_invite_result(room.invite_user_by_id(&uid).await)
    }

    pub async fn start_live_location(
        &self,
        room_id: String,
        duration_ms: u64,
        description: Option<String>,
    ) -> Result<String, FfiError> {
        let room = self.require_room(&room_id)?;
        // Like element-x, always stop any existing share first.
        let _ = timeout_compat(Duration::from_secs(30), room.stop_live_location_share()).await;
        let response = timeout_compat(
            Duration::from_secs(60),
            room.start_live_location_share(duration_ms, description),
        )
        .await
        .map_err(|_| FfiError::Msg("Timeout starting live location share".into()))?
        .ffi()?;
        Ok(response.event_id.to_string())
    }

    pub async fn stop_live_location(&self, room_id: String) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        timeout_compat(Duration::from_secs(30), room.stop_live_location_share())
            .await
            .map_err(|_| FfiError::Msg("Timeout stopping live location share".into()))?
            .map(|_| ())
            .map_err(|e| Self::beacon_err(e))
    }

    pub async fn send_live_location(
        &self,
        room_id: String,
        geo_uri: String,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        timeout_compat(Duration::from_secs(30), room.send_location_beacon(geo_uri))
            .await
            .map_err(|_| FfiError::Msg("Timeout sending live location".into()))?
            .map(|_| ())
            .map_err(|e| Self::beacon_err(e))
    }

    pub async fn send_static_location(
        &self,
        room_id: String,
        geo_uri: String,
        body: Option<String>,
    ) -> Result<(), FfiError> {
        let room = self.require_room(&room_id)?;
        let msgtype = MessageType::Location(LocationMessageEventContent::new(
            body.unwrap_or_else(|| "Location".to_owned()),
            geo_uri,
        ));
        let content = RoomMessageEventContent::new(msgtype);
        room.send(content).await.ffi().map(|_| ())
    }

    fn beacon_err(e: matrix_sdk::BeaconError) -> FfiError {
        use matrix_sdk::BeaconError;
        match e {
            BeaconError::NotLive => FfiError::NotLive,
            BeaconError::NotFound => FfiError::BeaconNotFound,
            _ => FfiError::Msg(e.to_string()),
        }
    }

    pub async fn seen_by_for_event(
        &self,
        room_id: String,
        event_id: String,
        limit: u32,
    ) -> Result<Vec<SeenByEntry>, FfiError> {
        use matrix_sdk::ruma::api::client::profile::{AvatarUrl, DisplayName};
        let rid = Self::parse_rid(&room_id)?;
        let eid = Self::parse_eid(&event_id)?;
        let room = self.sdk.get_room(&rid).or_ffi("room not found")?;
        let tl = self
            .timeline_mgr
            .timeline_for(&rid)
            .await
            .or_ffi("timeline not available")?;
        let _ = tl.fetch_members().await;

        let me = self.sdk.user_id().map(|u| u.to_string());
        let mut member_map: HashMap<String, (Option<String>, Option<String>)> = HashMap::new();
        if let Ok(members) = room.members(RoomMemberships::ACTIVE).await {
            for m in members {
                member_map.insert(
                    m.user_id().to_string(),
                    (
                        m.display_name().map(|s| s.to_string()),
                        m.avatar_url().map(|u| u.to_string()),
                    ),
                );
            }
        }

        let (items, _) = tl.subscribe().await;
        let mut target_idx = None;
        for (idx, item) in items.iter().enumerate() {
            if let Some(ev) = item.as_event() {
                if ev.event_id() == Some(eid.as_ref()) {
                    target_idx = Some(idx);
                    break;
                }
            }
        }
        let Some(target_idx) = target_idx else {
            return Ok(vec![]);
        };

        let mut best_ts: HashMap<String, u64> = HashMap::new();
        for item in items.iter().skip(target_idx) {
            let Some(ev) = item.as_event() else { continue };
            for (uid, receipt) in ev.read_receipts().iter() {
                let uid_str = uid.to_string();
                if me.as_deref() == Some(uid_str.as_str()) {
                    continue;
                }
                let ts: u64 = receipt
                    .ts
                    .map(|t| t.0.into())
                    .unwrap_or_else(|| ev.timestamp().0.into());
                best_ts
                    .entry(uid_str)
                    .and_modify(|old| *old = (*old).max(ts))
                    .or_insert(ts);
            }
        }

        let mut out: Vec<SeenByEntry> = best_ts
            .into_iter()
            .map(|(user_id, ts)| {
                let (dn, au) = member_map.get(&user_id).cloned().unwrap_or((None, None));
                SeenByEntry {
                    user_id,
                    display_name: dn,
                    avatar_url: au,
                    ts_ms: Some(ts),
                }
            })
            .collect();

        for entry in out.iter_mut() {
            if entry.avatar_url.is_none() {
                if let Ok(uid) = entry.user_id.parse::<OwnedUserId>() {
                    if let Ok(profile) = self.sdk.account().fetch_user_profile_of(&uid).await {
                        entry.avatar_url = profile
                            .get_static::<AvatarUrl>()
                            .ok()
                            .flatten()
                            .map(|mxc| mxc.to_string());
                        if entry.display_name.is_none() {
                            entry.display_name = profile
                                .get_static::<DisplayName>()
                                .ok()
                                .flatten()
                                .map(|s| s.to_string());
                        }
                    }
                }
            }
        }

        out.sort_by_key(|e| std::cmp::Reverse(e.ts_ms.unwrap_or(0)));
        out.truncate(limit.max(1) as usize);
        Ok(out)
    }

    pub async fn account_management_url(&self) -> Result<Option<String>, FfiError> {
        let metadata = self.sdk.oauth().cached_server_metadata().await.ffi()?;
        Ok(metadata.account_management_uri.map(|u| u.to_string()))
    }

    pub async fn own_profile(&self) -> Result<OwnProfile, FfiError> {
        let user_id = self.sdk.user_id().or_ffi("No logged-in user")?;
        let display_name = self.sdk.account().get_display_name().await.ffi()?;
        let avatar_url = self
            .sdk
            .account()
            .get_avatar_url()
            .await
            .ffi()?
            .map(|url| url.to_string());

        let capabilities = self.sdk.homeserver_capabilities();
        let (can_change_display_name, can_change_avatar) = match (
            capabilities.can_change_displayname().await,
            capabilities.can_change_avatar().await,
        ) {
            (Ok(display_name), Ok(avatar)) => (display_name, avatar),
            _ => (true, true),
        };

        let (status_emoji, status_text, call_joined_ts_ms) = match self
            .sdk
            .account()
            .fetch_user_profile()
            .await
        {
            Ok(profile) => {
                let status = profile
                    .get_static::<matrix_sdk::ruma::profile::Status>()
                    .ok()
                    .flatten();
                let call = profile
                    .get_static::<matrix_sdk::ruma::profile::Call>()
                    .ok()
                    .flatten();
                (
                    status.as_ref().map(|s| s.emoji.clone()),
                    status.map(|s| s.text),
                    call.and_then(|c| c.call_joined_ts)
                        .map(|ts| i64::from(ts.get()) * 1000),
                )
            }
            Err(_) => (None, None, None),
        };

        Ok(OwnProfile {
            user_id: user_id.to_string(),
            display_name,
            avatar_url,
            can_change_display_name,
            can_change_avatar,
            status_emoji,
            status_text,
            call_joined_ts_ms,
        })
    }

    pub async fn set_display_name(&self, name: Option<String>) -> Result<(), FfiError> {
        let name = name.map(|n| n.trim().to_owned()).filter(|n| !n.is_empty());
        self.sdk
            .account()
            .set_display_name(name.as_deref())
            .await
            .ffi()
    }

    /// Uploads a banner image and stores its mxc in the profile banner field.
    pub async fn set_profile_banner(&self, bytes: Vec<u8>, mime: String) -> Result<String, FfiError> {
        use matrix_sdk::ruma::profile::ProfileFieldValue;

        let mime = crate::image_packs::parse_image_mime(&mime)?;
        let mxc = self
            .sdk
            .media()
            .upload(&mime, bytes, None)
            .await
            .map_err(FfiError::from)?
            .content_uri;
        let field = ProfileFieldValue::new(
            PROFILE_BANNER_FIELD,
            serde_json::Value::String(mxc.to_string()),
        )
        .map_err(|e| FfiError::Msg(format!("invalid profile field value: {e}")))?;
        self.sdk.account().set_profile_field(field).await.ffi()?;
        Ok(mxc.to_string())
    }

    pub async fn set_avatar(&self, bytes: Vec<u8>, mime: String) -> Result<String, FfiError> {
        let parsed = crate::image_packs::parse_avatar_mime(&mime)?;

        let mxc = self
            .sdk
            .account()
            .upload_avatar(&parsed, bytes)
            .await
            .map_err(FfiError::from)?;
        Ok(mxc.to_string())
    }

    pub async fn set_avatar_from_mxc(&self, mxc: String) -> Result<(), FfiError> {
        let uri = <&matrix_sdk::ruma::MxcUri>::try_from(mxc.as_str())
            .map_err(|e| FfiError::Msg(e.to_string()))?;
        self.sdk.account().set_avatar_url(Some(uri)).await.ffi()
    }

    pub async fn remove_avatar(&self) -> Result<(), FfiError> {
        self.sdk.account().set_avatar_url(None).await.ffi()
    }

    pub async fn set_user_status(&self, emoji: String, text: String) -> Result<(), FfiError> {
        self.sdk
            .account()
            .set_status(emoji, text)
            .await
            .map_err(FfiError::from)
    }

    pub async fn clear_user_status(&self) -> Result<(), FfiError> {
        self.sdk.account().clear_status().await.map_err(FfiError::from)
    }

    pub async fn set_user_call(&self, joined_ts_ms: Option<i64>) -> Result<(), FfiError> {
        use matrix_sdk::ruma::{SecondsSinceUnixEpoch, UInt};

        let joined = joined_ts_ms
            .filter(|ms| *ms >= 0)
            .and_then(|ms| UInt::try_from(ms / 1000).ok())
            .map(SecondsSinceUnixEpoch);
        self.sdk
            .account()
            .set_call(joined)
            .await
            .map_err(FfiError::from)
    }

    pub async fn clear_user_call(&self) -> Result<(), FfiError> {
        self.sdk.account().clear_call().await.map_err(FfiError::from)
    }

    /// Changes the account password. `m.login.password` is the only auth stage
    /// this client can complete, so anything else is reported as unsupported.
    pub async fn change_password(
        &self,
        current_password: String,
        new_password: String,
        logout_devices: bool,
    ) -> Result<ChangePasswordOutcome, FfiError> {
        use matrix_sdk::ruma::api::client::{
            account::change_password,
            uiaa::{AuthData, Password as UiaaPassword, UserIdentifier},
        };
        use matrix_sdk::ruma::assign;

        let user_id = self.sdk.user_id().or_ffi("not logged in")?;

        let request = |auth: Option<AuthData>| {
            assign!(change_password::v3::Request::new(new_password.clone()), {
                logout_devices,
                auth,
            })
        };

        // The first request carries no auth, which per spec always fails with
        // the flows the homeserver allows. That answers whether a password
        // stage exists before the user's credentials are spent.
        let uiaa_session = match self.sdk.send(request(None)).await {
            Ok(_) => {
                return Ok(ChangePasswordOutcome {
                    kind: ChangePasswordKind::Success,
                    message: None,
                });
            }
            Err(ref e) => match e.as_uiaa_response() {
                Some(uiaa) if uiaa_can_finish_with_password(uiaa) => uiaa.session.clone(),
                Some(_) => {
                    return Ok(ChangePasswordOutcome {
                        kind: ChangePasswordKind::Unsupported,
                        message: None,
                    });
                }
                None => return Ok(change_password_outcome(e)),
            },
        };

        let mut auth_data = UiaaPassword::new(
            UserIdentifier::Matrix(MatrixUserIdentifier::new(user_id.to_string())),
            current_password,
        );
        auth_data.session = uiaa_session;

        match self.sdk.send(request(Some(AuthData::Password(auth_data)))).await {
            Ok(_) => Ok(ChangePasswordOutcome {
                kind: ChangePasswordKind::Success,
                message: None,
            }),
            Err(e) => Ok(change_password_outcome(&e)),
        }
    }

    /// Whether the homeserver lets this account set extended profile fields (MSC4133).
    pub async fn can_set_profile_fields(&self) -> Result<bool, FfiError> {
        Ok(self
            .sdk
            .homeserver_capabilities()
            .extended_profile_fields()
            .await
            .ffi()?
            .enabled)
    }

    pub async fn own_profile_fields(&self) -> Result<Vec<ProfileField>, FfiError> {
        let profile = self.sdk.account().fetch_user_profile().await.ffi()?;
        Ok(profile
            .iter()
            .filter(|(name, _)| {
                name.as_str() != "displayname"
                    && name.as_str() != "avatar_url"
                    && name.as_str() != "org.matrix.msc4426.status"
                    && name.as_str() != "org.matrix.msc4426.call"
            })
            .map(|(name, value)| ProfileField {
                name: name.clone(),
                value: match value {
                    serde_json::Value::String(text) => text.clone(),
                    other => other.to_string(),
                },
            })
            .collect())
    }

    pub async fn set_profile_field(&self, name: String, value: String) -> Result<(), FfiError> {
        use matrix_sdk::ruma::profile::ProfileFieldValue;

        let name = name.trim().to_owned();
        if name.is_empty() {
            return Err(ffi_err!("profile field name is empty"));
        }
        // Values are JSON: objects and arrays are sent as structured data, anything
        // else is a plain string.
        let trimmed = value.trim_start();
        let value = if trimmed.starts_with('{') || trimmed.starts_with('[') {
            serde_json::from_str(&value)
                .map_err(|e| FfiError::Msg(format!("invalid profile field value: {e}")))?
        } else {
            serde_json::Value::String(value)
        };
        let field = ProfileFieldValue::new(&name, value)
            .map_err(|e| FfiError::Msg(format!("invalid profile field value: {e}")))?;
        self.sdk.account().set_profile_field(field).await.ffi()
    }

    pub async fn delete_profile_field(&self, name: String) -> Result<(), FfiError> {
        use matrix_sdk::ruma::profile::ProfileFieldName;

        let field: ProfileFieldName = name.trim().into();
        self.sdk.account().delete_profile_field(field).await.ffi()
    }

    pub async fn paginate_thread(
        &self,
        room_id: String,
        root_event_id: String,
        count: u16,
    ) -> Result<bool, FfiError> {
        let rid = OwnedRoomId::try_from(room_id.as_str())
            .map_err(|_| FfiError::Msg("invalid room id".into()))?;
        let root = OwnedEventId::try_from(root_event_id.as_str())
            .map_err(|_| FfiError::Msg("invalid event id".into()))?;
        let cache = self.sdk.event_cache().ok_or_else(|| {
            FfiError::Msg("event cache is disabled".into())
        })?;
        let (cache, _drop_handles) = cache.thread(&rid, &root).await.ffi()?;
        let outcome = cache.pagination().run_backwards_once(count).await.ffi()?;
        Ok(!outcome.reached_start && !outcome.events.is_empty())
    }

    pub async fn thread_summary(
        &self,
        room_id: String,
        root_event_id: String,
        per_page: u32,
        max_pages: u32,
    ) -> Result<ThreadSummary, FfiError> {
        use matrix_sdk::ruma::{
            api::Direction,
            api::client::relations::get_relating_events_with_rel_type as get_relating,
            events::relation::RelationType,
        };
        let rid = Self::parse_rid(&room_id)?;
        let root = Self::parse_eid(&root_event_id)?;
        let mut from: Option<String> = None;
        let mut pages = 0u32;
        let mut count: u64 = 0;
        let mut latest: Option<u64> = None;
        loop {
            pages += 1;
            if pages > max_pages.max(1) {
                break;
            }
            let mut req = get_relating::v1::Request::new(
                rid.clone(),
                root.clone(),
                RelationType::Thread,
            );
            req.dir = Direction::Backward;
            if let Some(f) = &from {
                req.from = Some(f.clone());
            }
            if per_page > 0 {
                req.limit = Some(per_page.into());
            }
            let resp = self.sdk.send(req).await.ffi()?;
            for raw in resp.chunk.iter() {
                if raw.deserialize().is_ok() {
                    count += 1;
                    let ts = raw
                        .get_field::<u64>("origin_server_ts")
                        .ok()
                        .flatten();
                    if let Some(ts) = ts {
                        if latest.map_or(true, |l| ts > l) {
                            latest = Some(ts);
                        }
                    }
                }
            }
            if resp.next_batch.is_none() {
                break;
            }
            from = resp.next_batch;
        }
        Ok(ThreadSummary {
            root_event_id,
            room_id,
            count,
            latest_ts_ms: latest,
        })
    }

    pub async fn thread_unread_counts(&self, room_id: String) -> Vec<ThreadUnreadCount> {
        let Some(room) = self.room(&room_id) else {
            return Vec::new();
        };

        let counts = match room.thread_unread_counts().await {
            Ok(counts) => counts,
            Err(err) => {
                warn!("failed to read thread unread counts for {room_id}: {err:?}");
                return Vec::new();
            }
        };

        counts
            .into_iter()
            .map(|counts| ThreadUnreadCount {
                thread_id: counts.thread_id.to_string(),
                unread_messages: counts.unread_messages,
                unread_notifications: counts.unread_notifications,
                unread_mentions: counts.unread_mentions,
            })
            .collect()
    }

    pub async fn send_queue_set_enabled(&self, enabled: bool) -> Result<(), FfiError> {
        self.sdk.send_queue().set_enabled(enabled).await;
        Ok(())
    }

    #[cfg(not(target_family = "wasm"))]
    pub async fn search_room(
        &self,
        room_id: String,
        query: String,
        limit: u32,
        offset: Option<u32>,
    ) -> Result<SearchPage, FfiError> {
        let limit_usize = (limit.max(1)).min(200) as usize;
        let rid = Self::parse_rid(&room_id)?;
        let Some(room) = self.sdk.get_room(&rid) else {
            return Ok(SearchPage {
                hits: vec![],
                next_offset: None,
            });
        };
        let event_ids = room
            .search(query.trim(), limit_usize, offset.map(|o| o as usize))
            .await
            .ffi()?
            .events;
        let me = self.sdk.user_id().map(|user| user.to_string()).unwrap_or_default();
        let mut slots: Vec<Option<SearchHit>> = vec![None; event_ids.len()];
        let mut pending: Vec<(usize, OwnedEventId)> = Vec::new();
        for (index, (_score, eid)) in event_ids.iter().enumerate() {
            if let Some((mev, mentions_me)) =
                map_event_id_via_timeline(&self.timeline_mgr, &self.sdk, &rid, eid).await
            {
                slots[index] = Some(SearchHit {
                    room_id: rid.to_string(),
                    event_id: mev.event_id.clone(),
                    sender: mev.sender.clone(),
                    body: mev.body.clone(),
                    timestamp_ms: mev.timestamp_ms,
                    thread_root_event_id: mev.thread_root_event_id.clone(),
                    mentions_me,
                });
            } else {
                pending.push((index, eid.clone()));
            }
        }
        if !pending.is_empty() {
            let rid_text = rid.to_string();
            let resolved = futures_util::stream::iter(pending.into_iter().map(|(index, eid)| {
                let room = room.clone();
                let rid_text = rid_text.clone();
                let me = me.clone();
                async move {
                    let event = room.load_or_fetch_event(&eid, None).await.ok()?;
                    search_hit_from_event(&event, &rid_text, &me).map(|hit| (index, hit))
                }
            }))
            .buffered(SEARCH_HIT_LOAD_CONCURRENCY)
            .filter_map(|hit| async move { hit })
            .collect::<Vec<(usize, SearchHit)>>()
            .await;
            for (index, hit) in resolved {
                slots[index] = Some(hit);
            }
        }
        let hits: Vec<SearchHit> = slots.into_iter().flatten().collect();
        let consumed = event_ids.len();
        let next_offset = if consumed == limit_usize {
            Some(offset.unwrap_or(0).saturating_add(consumed as u32))
        } else {
            None
        };
        Ok(SearchPage { hits, next_offset })
    }

    pub async fn typing_stream(
        &self,
        room_id: &OwnedRoomId,
    ) -> Option<(
        matrix_sdk::event_handler::EventHandlerDropGuard,
        impl futures_util::Stream<Item = Vec<String>>,
    )> {
        let room = self.sdk.get_room(room_id)?;
        // NOTE: the drop guard must stay alive for as long as the stream is
        // polled.
        let (guard, rx) = room.subscribe_to_typing_notifications();
        let stream = async_stream::stream! {
            let mut rx = rx;
            let mut cache: HashMap<OwnedUserId, String> = HashMap::new();
            while let Ok(user_ids) = rx.recv().await {
                let mut names = Vec::new();
                for uid in user_ids {
                    if let Some(n) = cache.get(&uid) { names.push(n.clone()); continue; }
                    let name = match room.get_member(&uid).await {
                        Ok(Some(m)) => m.display_name().map(|s| s.to_string()).unwrap_or_else(|| uid.localpart().to_string()),
                        _ => uid.localpart().to_string(),
                    };
                    cache.insert(uid.clone(), name.clone());
                    names.push(name);
                }
                names.sort(); names.dedup();
                yield names;
            }
        };
        Some((guard, stream))
    }

    pub async fn receipts_changed_stream(
        &self,
        room_id: &OwnedRoomId,
    ) -> Option<impl futures_util::Stream<Item = ()>> {
        let tl = self.timeline_mgr.timeline_for(room_id).await?;
        Some(tl.subscribe_own_user_read_receipts_changed().await)
    }

    pub async fn start_verification_inbox(&self, observer: &dyn VerificationInboxObserver) {
        self.sdk
            .encryption()
            .wait_for_e2ee_initialization_tasks()
            .await;
        let td_handler = self
            .sdk
            .observe_events::<ToDeviceKeyVerificationRequestEvent, ()>();
        let mut td_sub = td_handler.subscribe();
        let ir_handler = self.sdk.observe_events::<SyncRoomMessageEvent, Room>();
        let mut ir_sub = ir_handler.subscribe();
        let own_user = self.sdk.user_id().map(|u| u.to_owned());
        let own_device = self.sdk.device_id().map(|d| d.to_owned());
        let mut seen_flow_ids = HashSet::new();
        loop {
            tokio::select! {
                maybe = td_sub.next() => {
                    if let Some((ev, ())) = maybe {
                        if own_user.as_ref() == Some(&ev.sender)
                            && own_device.as_ref() == Some(&ev.content.from_device)
                        {
                            continue;
                        }
                        let flow_id = ev.content.transaction_id.to_string();
                        if !seen_flow_ids.insert(flow_id.clone()) {
                            continue;
                        }
                        let from_user = ev.sender.to_string();
                        let from_device = ev.content.from_device.to_string();
                        safe_call(|| observer.on_request(flow_id, from_user, from_device));
                    } else { break; }
                }
                maybe = ir_sub.next() => {
                    if let Some((ev, _room)) = maybe {
                        if let SyncRoomMessageEvent::Original(o) = ev {
                            if own_user.as_ref() == Some(&o.sender) { continue; }
                            if let MessageType::VerificationRequest(c) = &o.content.msgtype {
                                if own_user.as_ref() != Some(&c.to) { continue; }
                                let flow_id = o.event_id.to_string();
                                if !seen_flow_ids.insert(flow_id.clone()) {
                                    continue;
                                }
                                let from_user = o.sender.to_string();
                                let from_device = c.from_device.to_string();
                                safe_call(|| observer.on_request(flow_id, from_user, from_device));
                            }
                        }
                    } else { break; }
                }
            }
        }
    }

    pub fn apply_vector_diff<T: Clone>(items: &mut Vector<T>, diffs: Vec<VectorDiff<T>>) -> bool {
        let mut changed = false;
        for diff in diffs {
            match diff {
                VectorDiff::Reset { values } => {
                    *items = values;
                    changed = true;
                }
                VectorDiff::Clear => {
                    items.clear();
                    changed = true;
                }
                VectorDiff::PushFront { value } => {
                    items.insert(0, value);
                    changed = true;
                }
                VectorDiff::PushBack { value } => {
                    items.push_back(value);
                    changed = true;
                }
                VectorDiff::PopFront => {
                    if !items.is_empty() {
                        items.remove(0);
                        changed = true;
                    }
                }
                VectorDiff::PopBack => {
                    items.pop_back();
                    changed = true;
                }
                VectorDiff::Insert { index, value } => {
                    if index <= items.len() {
                        items.insert(index, value);
                        changed = true;
                    }
                }
                VectorDiff::Set { index, value } => {
                    if index < items.len() {
                        items[index] = value;
                        changed = true;
                    }
                }
                VectorDiff::Remove { index } => {
                    if index < items.len() {
                        items.remove(index);
                        changed = true;
                    }
                }
                VectorDiff::Truncate { length } => {
                    items.truncate(length);
                    changed = true;
                }
                VectorDiff::Append { values } => {
                    items.append(values);
                    changed = true;
                }
            }
        }
        changed
    }

    pub async fn build_room_list_snapshot(
        &self,
        items: &Vector<RoomListItem>,
    ) -> Vec<RoomListEntry> {
        let mut snapshot = Vec::with_capacity(items.len());
        for item in items.iter() {
            let room = &**item;
            let last_ts = room.recency_stamp().map_or(0, |s| s.into());
            let is_dm = room.is_dm();
            let mut avatar_url = room.avatar_url().map(|mxc| mxc.to_string());
            if avatar_url.is_none() && is_dm {
                avatar_url = Self::dm_peer_avatar_url(room, self.sdk.user_id()).await;
            }
            let latest_event = latest_room_event_for(room, &self.timeline_mgr).await;
            let membership = room_list_membership(room);
            let (thread_messages, thread_notifications, thread_mentions) =
                if matches!(room.state(), RoomState::Joined) {
                    Self::room_thread_unread_totals(room).await
                } else {
                    (0, 0, 0)
                };
            let (peer_status_emoji, peer_status_text, peer_call_joined_ts_ms) = if is_dm {
                Self::dm_peer_member(&room, self.sdk.user_id())
                    .await
                    .map(|member| {
                        (
                            member.status().map(|s| s.emoji.clone()),
                            member.status().map(|s| s.text.clone()),
                            member
                                .call()
                                .and_then(|c| c.call_joined_ts)
                                .map(|ts| i64::from(ts.get()) * 1000),
                        )
                    })
                    .unwrap_or((None, None, None))
            } else {
                (None, None, None)
            };
            snapshot.push(RoomListEntry {
                room_id: room.room_id().to_string(),
                name: item
                    .cached_display_name()
                    .clone()
                    .unwrap_or(RoomDisplayName::Named(room.room_id().to_string()))
                    .to_string(),
                last_ts,
                peer_status_emoji,
                peer_status_text,
                peer_call_joined_ts_ms,
                notifications: (room.num_unread_notifications() + thread_notifications)
                    .max(room.unread_notification_counts().notification_count),
                messages: room.num_unread_messages() + thread_messages,
                mentions: (room.num_unread_mentions() + thread_mentions)
                    .max(room.unread_notification_counts().highlight_count),
                marked_unread: room.is_marked_unread(),
                is_favourite: room.is_favourite(),
                is_low_priority: room.is_low_priority(),
                is_invited: matches!(room.state(), RoomState::Invited),
                is_space: room.is_space(),
                membership,
                avatar_url,
                is_dm,
                is_encrypted: matches!(
                    room.encryption_state(),
                    matrix_sdk::EncryptionState::Encrypted
                ),
                member_count: human_member_count(room, room.joined_members_count())
                    .min(u32::MAX as u64) as u32,
                topic: room.topic(),
                latest_event,
            });
        }
        snapshot
    }

    pub async fn wait_for_sync(&self) {
        self.sdk.wait_for_sync().await;
    }

    fn signing_key_differs(stored: Option<&str>, server: Option<&str>) -> bool {
        matches!((stored, server), (Some(a), Some(b)) if a != b)
    }

    pub async fn changed_signing_key_devices_for(
        &self,
        user_id: &OwnedUserId,
    ) -> Result<Vec<String>, FfiError> {
        use matrix_sdk::ruma::api::client::keys::get_keys::v3::Request;

        let user_id = user_id.clone();
        let mut device_keys = std::collections::BTreeMap::new();
        device_keys.insert(user_id.clone(), Vec::new());
        let mut request = Request::default();
        request.device_keys = device_keys;
        let response = self.sdk.send(request).await.ffi()?;
        let Some(server_devices) = response.device_keys.get(&user_id) else {
            return Ok(Vec::new());
        };

        let Ok(stored_devices) = self.sdk.encryption().get_user_devices(&user_id).await else {
            return Ok(Vec::new());
        };
        let stored_by_id: std::collections::HashMap<String, String> = stored_devices
            .devices()
            .map(|d| {
                (
                    d.device_id().to_string(),
                    d.ed25519_key().map(|k| k.to_base64()).unwrap_or_default(),
                )
            })
            .collect();

        let mut changed = Vec::new();
        for (device_id, raw) in server_devices {
            let Ok(server_keys) = raw.deserialize() else {
                continue;
            };
            let server_ed25519 = server_keys
                .keys
                .iter()
                .find_map(|(key_id, value)| {
                    (key_id.to_string() == format!("ed25519:{device_id}")).then_some(value.clone())
                });
            let stored = stored_by_id.get(device_id.as_str());
            if Self::signing_key_differs(stored.map(String::as_str), server_ed25519.as_deref()) {
                changed.push(device_id.to_string());
            }
        }
        Ok(changed)
    }

    pub fn own_device_id(&self) -> Option<OwnedDeviceId> {
        self.sdk.session_meta().map(|m| m.device_id.to_owned())
    }

    pub async fn rename_own_device(&self, name: &str) -> Result<(), FfiError> {
        use matrix_sdk::ruma::api::client::device::update_device;

        let name = name.trim();
        if name.is_empty() {
            return Err(FfiError::Msg("empty device name".into()));
        }
        let Some(device_id) = self.sdk.device_id() else {
            return Err(FfiError::Msg("no device id".into()));
        };
        let mut req = update_device::v3::Request::new(device_id.to_owned());
        req.display_name = Some(name.to_owned());
        self.sdk.send(req).await.ffi()?;
        Ok(())
    }

    pub async fn devices_for(
        &self,
        user_id: &OwnedUserId,
    ) -> Result<Vec<DeviceSummary>, FfiError> {
        let own_device_id = self
            .own_device_id()
            .map(|d| d.to_string())
            .unwrap_or_default();
        let is_own_user = self.sdk.user_id() == Some(user_id);
        let devices = self
            .sdk
            .encryption()
            .get_user_devices(user_id)
            .await
            .ffi()?;
        let changed: std::collections::HashSet<String> = self
            .changed_signing_key_devices_for(user_id)
            .await
            .unwrap_or_default()
            .into_iter()
            .collect();
        Ok(devices
            .devices()
            .map(|d| DeviceSummary {
                device_id: d.device_id().to_string(),
                display_name: d
                    .display_name()
                    .unwrap_or(d.device_id().as_str())
                    .to_string(),
                ed25519: d.ed25519_key().map(|k| k.to_base64()).unwrap_or_default(),
                is_own: is_own_user && d.device_id().to_string() == own_device_id,
                verified: d.is_verified(),
                signing_key_changed: changed.contains(d.device_id().as_str()),
            })
            .collect())
    }

    pub async fn session_hard_expired(&self) -> Result<bool, FfiError> {
        let request = matrix_sdk::ruma::api::client::account::whoami::v3::Request::new();
        let send = async {
            self.sdk
                .send(request)
                .with_request_config(
                    matrix_sdk::config::RequestConfig::new()
                        .disable_retry()
                        .timeout(Duration::from_secs(2)),
                )
                .await
        };
        let result = match timeout_compat(Duration::from_secs(2), send).await {
            Ok(result) => result,
            Err(()) => return Ok(false),
        };
        Ok(match result {
            Ok(_) => false,
            Err(e) => crate::is_hard_http_auth_error(&e),
        })
    }

    pub async fn total_unread_notifications(&self) -> u64 {
        self.sdk.total_unread_notifications()
    }

    pub async fn supports_delayed_events(&self) -> Result<bool, FfiError> {
        use matrix_sdk::ruma::api::FeatureFlag;

        let features = timeout_compat(Duration::from_secs(10), self.sdk.unstable_features())
            .await
            .map_err(|()| FfiError::Msg("delayed event capability check timed out".into()))?
            .ffi()?;
        Ok(features.contains(&FeatureFlag::Msc4140))
    }

    pub async fn list_delayed_events(&self) -> Result<Vec<crate::types::DelayedEventInfo>, FfiError> {
        use matrix_sdk::ruma::api::client::delayed_events::get_all_delayed_events::msc4140::Request;

        let response = self.sdk.send(Request::new()).await.ffi()?;
        Ok(response
            .delayed_events
            .into_iter()
            .filter(|event| event.finalized_ts.is_none())
            .map(|event| {
                let delay_ms = i64::try_from(event.delay.as_millis()).unwrap_or(i64::MAX);
                let running_since_ms = i64::from(event.running_since.get());
                crate::types::DelayedEventInfo {
                    delay_id: event.delay_id,
                    room_id: event.room_id.to_string(),
                    send_at_ms: running_since_ms.saturating_add(delay_ms),
                    event_type: serde_json::to_value(&event.event_type)
                        .ok()
                        .and_then(|value| value.as_str().map(str::to_owned))
                        .unwrap_or_default(),
                    content_json: event.content.json().get().to_owned(),
                    delay_ms,
                }
            })
            .collect())
    }

    pub async fn send_message_delayed(
        &self,
        room_id: String,
        body: String,
        formatted_body: Option<String>,
        delay_ms: u64,
    ) -> Result<String, FfiError> {
        if !self.supports_delayed_events().await? {
            return Err(FfiError::Msg("homeserver does not support delayed events".into()));
        }
        let room = self.room(&room_id).ok_or_else(|| FfiError::Msg("room not found".into()))?;
        let content = typed_content(&body, formatted_body.as_deref(), MessageSendType::Text);
        let json = serde_json::to_value(content).map_err(|e| FfiError::Msg(e.to_string()))?;
        let response = room
            .send_raw("m.room.message", json)
            .into_delayed(Duration::from_millis(delay_ms))
            .await
            .ffi()?;
        if response.delay_id.is_empty() {
            return Err(FfiError::Msg("homeserver did not schedule the message".into()));
        }
        Ok(response.delay_id)
    }

    pub async fn update_delayed_event(&self, delay_id: String, action: String) -> Result<(), FfiError> {
        use matrix_sdk::ruma::api::client::delayed_events::update_delayed_event::UpdateAction;
        let action = match action.as_str() {
            "cancel" => UpdateAction::Cancel,
            "send" => UpdateAction::Send,
            "restart" => UpdateAction::Restart,
            other => return Err(FfiError::Msg(format!("unknown delayed event action: {other}"))),
        };
        self.sdk.update_delayed_event(delay_id, action, None).await.ffi()?;
        Ok(())
    }

    pub async fn has_encrypted_rooms(&self) -> Result<bool, FfiError> {
        #[cfg(target_family = "wasm")]
        {
            return Ok(self.sdk.joined_rooms().iter().any(|room| {
                !room.is_space()
                    && matches!(
                        room.encryption_state(),
                        matrix_sdk::EncryptionState::Encrypted | matrix_sdk::EncryptionState::Unknown
                    )
            }));
        }
        #[cfg(not(target_family = "wasm"))]
        {
            self.sdk.has_encrypted_rooms(Duration::from_secs(10)).await.ffi()
        }
    }

    pub async fn fetch_missing_global_profiles(&self) {
        for room in self.sdk.joined_rooms() {
            let _ = room.fetch_missing_global_profiles_in_background().await;
        }
    }

    #[cfg(not(target_family = "wasm"))]
    pub async fn clear_search_index(&self) -> Result<(), FfiError> {
        self.sdk.search_index().clear().await.ffi()
    }

    #[cfg(not(target_family = "wasm"))]
    pub async fn run_search_backfill(&self) -> Result<(), FfiError> {
        use matrix_sdk::event_cache::SearchBackfillStrategy;
        let Some(cache) = self.sdk.event_cache() else {
            return Ok(());
        };
        cache.run_search_backfill(SearchBackfillStrategy::Foreground).await;
        Ok(())
    }

    pub async fn fetch_retention_configuration(&self) -> Result<bool, FfiError> {
        Ok(self.sdk.fetch_retention_configuration().await.ffi()?.is_some())
    }
}

pub(crate) fn map_send_queue_error(
    error: matrix_sdk::send_queue::SendQueueRoomError,
) -> Option<SendUpdate> {
    tracing::warn!(
        "Send queue error for room {} (recoverable={}): {:?}",
        error.room_id, error.is_recoverable, error.error
    );
    error.is_recoverable.then(|| SendUpdate {
        room_id: error.room_id.to_string(),
        txn_id: String::new(),
        attempts: 0,
        state: SendState::Failed,
        event_id: None,
        error: Some(format!("{:?}", error.error)),
    })
}

pub(crate) fn map_send_queue_update(
    room_id: &str,
    update: matrix_sdk::send_queue::RoomSendQueueUpdate,
    attempts: &mut HashMap<String, u32>,
) -> Option<SendUpdate> {
    use matrix_sdk::send_queue::RoomSendQueueUpdate as U;
    match update {
        U::NewLocalEvent(local) => Some(SendUpdate {
            room_id: room_id.to_string(),
            txn_id: local.transaction_id.to_string(),
            attempts: 0,
            state: SendState::Enqueued,
            event_id: None,
            error: None,
        }),
        U::RetryEvent { transaction_id } => {
            let k = format!("{room_id}|{transaction_id}");
            let n = attempts.entry(k).and_modify(|v| *v += 1).or_insert(1);
            Some(SendUpdate {
                room_id: room_id.to_string(),
                txn_id: transaction_id.to_string(),
                attempts: *n,
                state: SendState::Retrying,
                event_id: None,
                error: None,
            })
        }
        U::SentEvent {
            transaction_id,
            event_id,
        } => {
            attempts.remove(&format!("{room_id}|{transaction_id}"));
            Some(SendUpdate {
                room_id: room_id.to_string(),
                txn_id: transaction_id.to_string(),
                attempts: 0,
                state: SendState::Sent,
                event_id: Some(event_id.to_string()),
                error: None,
            })
        }
        U::SendError {
            transaction_id,
            error,
            is_recoverable,
        } => {
            let k = format!("{room_id}|{transaction_id}");
            let n = attempts.entry(k).and_modify(|v| *v += 1).or_insert(1);
            Some(SendUpdate {
                room_id: room_id.to_string(),
                txn_id: transaction_id.to_string(),
                attempts: *n,
                state: SendState::Failed,
                event_id: None,
                error: Some(format!("{error:?} (recoverable={is_recoverable})")),
            })
        }
        U::CancelledLocalEvent { transaction_id } => {
            attempts.remove(&format!("{room_id}|{transaction_id}"));
            Some(SendUpdate {
                room_id: room_id.to_string(),
                txn_id: transaction_id.to_string(),
                attempts: 0,
                state: SendState::Failed,
                event_id: None,
                error: Some("Cancelled".into()),
            })
        }
        _ => None,
    }
}

pub(crate) fn room_call_is_audio(room: &matrix_sdk::Room) -> Option<bool> {
    match room.active_room_call_consensus_intent() {
        matrix_sdk::CallIntentConsensus::Full(intent)
        | matrix_sdk::CallIntentConsensus::Partial { intent, .. } => Some(matches!(
            intent,
            matrix_sdk::ruma::events::rtc::notification::CallIntent::Audio
        )),
        matrix_sdk::CallIntentConsensus::None => None,
    }
}

#[cfg(test)]
mod profile_card_tests {
    use super::*;
    use serde_json::json;

    fn response(fields: serde_json::Value) -> ProfileResponse {
        fields
            .as_object()
            .unwrap()
            .iter()
            .map(|(name, value)| (name.clone(), value.clone()))
            .collect()
    }

    #[test]
    fn bio_uses_plain_text_from_the_preferred_field() {
        let profile = response(json!({
            "m.biography": { "m.text": [
                { "body": "<b>ignored</b>", "mimetype": "text/html" },
                { "body": "plain bio" }
            ]},
            "gay.fomx.biography": { "m.text": [{ "body": "older bio" }] },
        }));
        assert_eq!(CoreClient::profile_bio(&profile).as_deref(), Some("plain bio"));
    }

    #[test]
    fn bio_falls_back_when_preferred_field_is_malformed() {
        let profile = response(json!({
            "m.biography": { "m.text": "not an array" },
            "gay.fomx.biography": { "m.text": [{ "body": "older bio" }] },
        }));
        assert_eq!(CoreClient::profile_bio(&profile).as_deref(), Some("older bio"));
    }

    #[test]
    fn pronouns_and_status_follow_sable_shape() {
        let profile = response(json!({
            "io.fsky.nyx.pronouns": [
                { "summary": "they/them", "language": "en" },
                { "summary": 5 }
            ],
            "org.matrix.msc4426.status": { "text": "waiting", "emoji": "⌛" },
            "m.status": { "text": "newer" },
        }));
        assert_eq!(CoreClient::profile_pronouns(&profile), ["they/them"]);
        assert_eq!(
            CoreClient::profile_status(&profile),
            (Some("⌛".to_owned()), Some("waiting".to_owned()))
        );
    }
}

#[cfg(test)]
mod signing_key_tests {
    use super::CoreClient;

    #[test]
    fn differing_keys_are_flagged() {
        assert!(CoreClient::signing_key_differs(Some("old"), Some("new")));
    }

    #[test]
    fn identical_or_missing_keys_are_not_flagged() {
        assert!(!CoreClient::signing_key_differs(Some("same"), Some("same")));
        assert!(!CoreClient::signing_key_differs(None, Some("new")));
        assert!(!CoreClient::signing_key_differs(Some("old"), None));
        assert!(!CoreClient::signing_key_differs(None, None));
    }
}
