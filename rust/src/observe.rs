use crate::core::CoreClient;
use crate::spawn_detached;
use crate::types::*;
use crate::{
    count_thread_items, count_visible_room_view, map_live_location_share,
    map_live_location_vec_diff, map_timeline_item, missing_reply_event_id,
    paginate_backwards_visible, paginate_thread_items, safe_call,
};
use futures_util::StreamExt;
use matrix_sdk::Room;
use matrix_sdk::ruma::events::call::invite::OriginalSyncCallInviteEvent;
use matrix_sdk::ruma::{OwnedEventId, OwnedRoomId};
use matrix_sdk_ui::eyeball_im::VectorDiff;
use matrix_sdk_ui::timeline::Timeline;
use std::sync::Arc;
use std::time::Duration;
use tracing::{info, warn};

impl CoreClient {
    pub(crate) async fn drive_typing(&self, room_id: &OwnedRoomId, obs: Arc<dyn TypingObserver>) {
        let Some((_guard, stream)) = self.typing_stream(room_id).await else {
            return;
        };
        futures_util::pin_mut!(stream);
        let mut last: Vec<String> = Vec::new();
        while let Some(names) = stream.next().await {
            if names != last {
                last = names.clone();
                safe_call(|| obs.on_update(names));
            }
        }
    }

    pub(crate) async fn drive_receipts(
        &self,
        room_id: &OwnedRoomId,
        obs: Arc<dyn ReceiptsObserver>,
    ) {
        let Some(mut stream) = self.receipts_changed_stream(room_id).await else {
            return;
        };
        while let Some(()) = stream.next().await {
            safe_call(|| obs.on_changed());
        }
    }

    pub(crate) async fn drive_own_receipt(
        &self,
        room_id: &OwnedRoomId,
        obs: Arc<dyn ReceiptsObserver>,
    ) {
        let Some(mut stream) = self.receipts_changed_stream(room_id).await else {
            return;
        };
        while let Some(()) = stream.next().await {
            safe_call(|| obs.on_changed());
        }
    }

    pub(crate) async fn drive_room_call_state(
        &self,
        room_id: &OwnedRoomId,
        obs: Arc<dyn RoomCallStateObserver>,
    ) {
        let Some(room) = self.sdk.get_room(room_id) else {
            return;
        };
        let mut rx = room.subscribe_to_updates();
        let mut last = Self::snapshot_room_call_state(&room);
        safe_call(|| obs.on_update(last.clone()));
        loop {
            match rx.recv().await {
                Ok(_) => {}
                Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
                Err(tokio::sync::broadcast::error::RecvError::Lagged(skipped)) => {
                    // Fall through to the re-read below: the snapshot heals the gap.
                    warn!(room_id = %room_id, skipped, "room call-state updates lagged; re-reading snapshot");
                }
            }
            let next = Self::snapshot_room_call_state(&room);
            if next != last {
                last = next.clone();
                safe_call(|| obs.on_update(next));
            }
        }
    }

    pub(crate) async fn drive_room_info(
        &self,
        room_id: &OwnedRoomId,
        obs: Arc<dyn RoomInfoObserver>,
    ) {
        let Some(room) = self.sdk.get_room(room_id) else {
            return;
        };
        let mut rx = room.subscribe_to_updates();
        let mut last: Option<RoomInfoSnapshot> = None;
        loop {
            if last.is_none() {
                match self.build_room_info_snapshot(&room).await {
                    Ok(first) => {
                        last = Some(first.clone());
                        safe_call(|| obs.on_update(first));
                    }
                    Err(e) => {
                        warn!(room_id = %room_id, "observe_room_info: snapshot failed: {e}; retrying after the next room update");
                    }
                }
            }
            match rx.recv().await {
                Ok(_) => {}
                Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
                Err(tokio::sync::broadcast::error::RecvError::Lagged(skipped)) => {
                    warn!(room_id = %room_id, skipped, "room info updates lagged; re-reading snapshot");
                }
            }
            if last.is_none() {
                continue;
            }
            let Ok(next) = self.build_room_info_snapshot(&room).await else {
                continue;
            };
            if last.as_ref() != Some(&next) {
                last = Some(next.clone());
                safe_call(|| obs.on_update(next));
            }
        }
    }

    pub(crate) async fn drive_room_membership(
        &self,
        room_id: &OwnedRoomId,
        obs: Arc<dyn RoomMembershipObserver>,
    ) {
        let Some(room) = self.sdk.get_room(room_id) else {
            safe_call(|| obs.on_change(None));
            return;
        };
        let mut rx = room.subscribe_to_updates();
        let mut last = self.room_membership_of(room_id);
        safe_call(|| obs.on_change(last.clone()));
        loop {
            match rx.recv().await {
                Ok(_) => {}
                Err(tokio::sync::broadcast::error::RecvError::Lagged(skipped)) => {
                    warn!(room_id = %room_id, skipped, "room membership updates lagged; re-reading");
                }
                Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
            }
            let current = self.room_membership_of(room_id);
            if last != current {
                last = current.clone();
                safe_call(|| obs.on_change(current));
            }
        }
    }

    pub(crate) async fn drive_call_decline(
        &self,
        room_id: &OwnedRoomId,
        notification_event_id: &OwnedEventId,
        obs: Arc<dyn CallDeclineObserver>,
    ) {
        let Some(room) = self.sdk.get_room(room_id) else {
            return;
        };
        let (_guard, mut rx) = room.subscribe_to_call_decline_events(notification_event_id);
        loop {
            match rx.recv().await {
                Ok(decliner) => safe_call(|| obs.on_decline(decliner.to_string())),
                // Lagged means we may have missed a decline: keep listening
                // (future declines still arrive). The ringing timeout and the
                // room call-state observer remain as backstops. Only Closed
                // ends the stream.
                Err(tokio::sync::broadcast::error::RecvError::Lagged(skipped)) => {
                    warn!(room_id = %room_id, notification_event_id = %notification_event_id, skipped, "call-decline updates lagged; a decline may have been missed");
                    continue;
                }
                Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
            }
        }
    }

    pub(crate) async fn drive_live_location(
        &self,
        room_id: &OwnedRoomId,
        obs: Arc<dyn LiveLocationObserver>,
    ) {
        let Some(room) = self.sdk.get_room(room_id) else {
            return;
        };
        let observable = room.live_locations_observer().await;
        let (initial_shares, stream) = observable.subscribe();
        // Keep observable alive so its event handlers stay registered.
        let _observable = observable;
        let mut all_shares: Vec<LiveLocationShareInfo> =
            initial_shares.iter().map(map_live_location_share).collect();
        safe_call(|| obs.on_update(all_shares.clone()));
        let mut stream = stream;
        while let Some(diffs) = stream.next().await {
            for diff in diffs {
                if let Some(mapped) = map_live_location_vec_diff(diff) {
                    match mapped {
                        VectorDiff::Insert { index, value } => {
                            let idx = index.min(all_shares.len());
                            if idx != index {
                                warn!("live-location Insert OOB: {index}");
                            }
                            all_shares.insert(idx, value);
                        }
                        VectorDiff::Set { index, value } => {
                            if let Some(slot) = all_shares.get_mut(index) {
                                *slot = value;
                            } else {
                                warn!("live-location Set OOB: {index}");
                            }
                        }
                        VectorDiff::Remove { index } => {
                            if index < all_shares.len() {
                                all_shares.remove(index);
                            } else {
                                warn!("live-location Remove OOB: {index}");
                            }
                        }
                        VectorDiff::PushBack { value } => all_shares.push(value),
                        VectorDiff::PopBack => {
                            all_shares.pop();
                        }
                        VectorDiff::PushFront { value } => all_shares.insert(0, value),
                        VectorDiff::PopFront => {
                            if !all_shares.is_empty() {
                                all_shares.remove(0);
                            } else {
                                warn!("live-location PopFront on empty");
                            }
                        }
                        VectorDiff::Clear => all_shares.clear(),
                        VectorDiff::Truncate { length } => all_shares.truncate(length),
                        VectorDiff::Append { values } => all_shares.extend(values),
                        VectorDiff::Reset { values } => {
                            all_shares = values.into_iter().collect();
                        }
                    }
                }
            }
            safe_call(|| obs.on_update(all_shares.clone()));
        }
    }

    pub(crate) async fn drive_call_inbox(&self, obs: Arc<dyn CallObserver>) {
        let handler = self
            .sdk
            .observe_events::<OriginalSyncCallInviteEvent, Room>();
        let mut sub = handler.subscribe();
        while let Some((ev, room)) = sub.next().await {
            let invite = CallInvite {
                room_id: room.room_id().to_string(),
                sender: ev.sender.to_string(),
                call_id: ev.content.call_id.to_string(),
                is_video: ev.content.offer.sdp.contains("m=video"),
                ts_ms: ev.origin_server_ts.0.into(),
            };
            safe_call(|| obs.on_invite(invite));
        }
    }

    pub(crate) async fn drive_recovery_state(&self, obs: Arc<dyn RecoveryStateObserver>) {
        let mut stream = self.sdk.encryption().recovery().state_stream();
        while let Some(state) = stream.next().await {
            let mapped = match state {
                matrix_sdk::encryption::recovery::RecoveryState::Disabled => {
                    RecoveryState::Disabled
                }
                matrix_sdk::encryption::recovery::RecoveryState::Enabled => RecoveryState::Enabled,
                matrix_sdk::encryption::recovery::RecoveryState::Incomplete => {
                    RecoveryState::Incomplete
                }
                _ => RecoveryState::Unknown,
            };
            safe_call(|| obs.on_update(mapped));
        }
    }

    pub(crate) async fn drive_backup_state(&self, obs: Arc<dyn BackupStateObserver>) {
        let mut stream = self.sdk.encryption().backups().state_stream();
        while let Some(state) = stream.next().await {
            let mapped = match state {
                Ok(matrix_sdk::encryption::backups::BackupState::Unknown) => BackupState::Unknown,
                Ok(matrix_sdk::encryption::backups::BackupState::Creating) => BackupState::Creating,
                Ok(matrix_sdk::encryption::backups::BackupState::Enabling) => BackupState::Enabling,
                Ok(matrix_sdk::encryption::backups::BackupState::Resuming) => BackupState::Resuming,
                Ok(matrix_sdk::encryption::backups::BackupState::Enabled) => BackupState::Enabled,
                Ok(matrix_sdk::encryption::backups::BackupState::Downloading) => {
                    BackupState::Downloading
                }
                Ok(matrix_sdk::encryption::backups::BackupState::Disabling) => {
                    BackupState::Disabling
                }
                Err(e) => {
                    warn!("backup state query failed: {e:?}");
                    BackupState::Unknown
                }
            };
            safe_call(|| obs.on_update(mapped));
        }
    }
}

pub(crate) async fn drive_timeline(
    tl: Arc<Timeline>,
    room_id: &OwnedRoomId,
    me: &str,
    obs: Arc<dyn TimelineObserver>,
    thread_root: Option<&OwnedEventId>,
) {
    {
        let before = if thread_root.is_some() {
            count_thread_items(&tl, room_id, me).await
        } else {
            count_visible_room_view(&tl, room_id, me).await
        };
        if before < 20 {
            let want = 20usize.saturating_sub(before);
            if thread_root.is_some() {
                let _ = paginate_thread_items(&tl, room_id, me, want).await;
            } else {
                let _ = paginate_backwards_visible(&tl, room_id, me, want).await;
            }
        }
    }

    let (items, mut stream) = tl.subscribe().await;

    let mut entries: Vec<TimelineEntry> = Vec::with_capacity(items.len());
    let mut reset_values: Vec<MessageEvent> = Vec::with_capacity(items.len());
    for item in items.iter() {
        let mapped = map_timeline_item(item, room_id, &tl, me);
        entries.push(TimelineEntry {
            id: item.unique_id().0.to_string(),
            mapped: mapped.is_some(),
        });
        if let Some(ev) = mapped {
            reset_values.push(ev);
        }
    }

    info!(
        "observe_timeline Reset room={} cached_items={} mapped={}",
        room_id,
        items.len(),
        reset_values.len()
    );
    safe_call(|| obs.on_diff(TimelineDiffKind::Reset { values: reset_values }));

    for it in items.iter() {
        if let Some(ev) = it.as_event() {
            if let Some(eid) = missing_reply_event_id(ev) {
                let tlc = tl.clone();
                spawn_detached!(async move {
                    let _ = tlc.fetch_details_for_event(eid.as_ref()).await;
                });
            }
        }
    }

    while let Some(diffs) = stream.next().await {
        let mut diffs = diffs.into_iter().peekable();
        let mut suppressed_remove: Option<String> = None;
        while let Some(diff) = diffs.next() {
            match diff {
                VectorDiff::Append { values } => {
                    let mut mapped = Vec::with_capacity(values.len());
                    for value in values.iter() {
                        let ev = map_timeline_item(value, room_id, &tl, me);
                        entries.push(TimelineEntry {
                            id: value.unique_id().0.to_string(),
                            mapped: ev.is_some(),
                        });
                        if let Some(ev) = ev {
                            mapped.push(ev);
                        }
                    }
                    if !mapped.is_empty() {
                        safe_call(|| obs.on_diff(TimelineDiffKind::Append { values: mapped }));
                    }
                }
                VectorDiff::PushBack { value } => {
                    let ev = map_timeline_item(&value, room_id, &tl, me);
                    let item_id = value.unique_id().0.to_string();
                    let suppressed = suppressed_remove.as_deref() == Some(item_id.as_str());
                    suppressed_remove = None;
                    entries.push(TimelineEntry {
                        id: item_id.clone(),
                        mapped: ev.is_some(),
                    });
                    if let Some(ev) = ev {
                        safe_call(|| obs.on_diff(TimelineDiffKind::PushBack { value: ev }));
                    } else if suppressed {
                        safe_call(|| obs.on_diff(TimelineDiffKind::RemoveByItemId { item_id }));
                    }
                }
                VectorDiff::PushFront { value } => {
                    let ev = map_timeline_item(&value, room_id, &tl, me);
                    let item_id = value.unique_id().0.to_string();
                    let suppressed = suppressed_remove.as_deref() == Some(item_id.as_str());
                    suppressed_remove = None;
                    entries.insert(
                        0,
                        TimelineEntry {
                            id: item_id.clone(),
                            mapped: ev.is_some(),
                        },
                    );
                    if let Some(ev) = ev {
                        safe_call(|| obs.on_diff(TimelineDiffKind::PushFront { value: ev }));
                    } else if suppressed {
                        safe_call(|| obs.on_diff(TimelineDiffKind::RemoveByItemId { item_id }));
                    }
                }
                VectorDiff::Insert { index, value } => {
                    let at = index.min(entries.len());
                    let event_index = entries[..at].iter().filter(|e| e.mapped).count();
                    let ev = map_timeline_item(&value, room_id, &tl, me);
                    let item_id = value.unique_id().0.to_string();
                    let suppressed = suppressed_remove.as_deref() == Some(item_id.as_str());
                    suppressed_remove = None;
                    entries.insert(
                        at,
                        TimelineEntry {
                            id: item_id.clone(),
                            mapped: ev.is_some(),
                        },
                    );
                    if let Some(ev) = ev {
                        safe_call(|| {
                            obs.on_diff(TimelineDiffKind::Insert {
                                index: event_index as u32,
                                item_id,
                                value: ev,
                            })
                        });
                    } else if suppressed {
                        safe_call(|| obs.on_diff(TimelineDiffKind::RemoveByItemId { item_id }));
                    }
                }
                VectorDiff::Set { index, value } => {
                    let Some(previous) = entries.get(index).map(|e| (e.id.clone(), e.mapped)) else {
                        continue;
                    };
                    let event_index = entries[..index].iter().filter(|e| e.mapped).count();
                    let ev = map_timeline_item(&value, room_id, &tl, me);
                    let item_id = value.unique_id().0.to_string();
                    entries[index] = TimelineEntry {
                        id: item_id.clone(),
                        mapped: ev.is_some(),
                    };
                    match ev {
                        Some(ev) if previous.0 != item_id => {
                            safe_call(|| {
                                obs.on_diff(TimelineDiffKind::RemoveByItemId {
                                    item_id: previous.0.clone(),
                                })
                            });
                            safe_call(|| {
                                obs.on_diff(TimelineDiffKind::Insert {
                                    index: event_index as u32,
                                    item_id,
                                    value: ev,
                                })
                            });
                        }
                        Some(ev) => safe_call(|| {
                            obs.on_diff(TimelineDiffKind::UpdateByItemId { item_id, value: ev })
                        }),
                        None if previous.1 => safe_call(|| {
                            obs.on_diff(TimelineDiffKind::RemoveByItemId { item_id: previous.0 })
                        }),
                        None => {}
                    }
                }
                VectorDiff::Remove { index } => {
                    let removed = entries.get(index).map(|entry| (entry.id.clone(), entry.mapped));
                    let replacement = diffs.peek().and_then(|next| match next {
                        VectorDiff::Insert { value, .. }
                        | VectorDiff::PushBack { value }
                        | VectorDiff::PushFront { value } => {
                            Some(value.unique_id().0.to_string())
                        }
                        _ => None,
                    });
                    let replaced = removed
                        .as_ref()
                        .is_some_and(|(id, _)| replacement.as_deref() == Some(id.as_str()));
                    if replaced {
                        entries.remove(index);
                        suppressed_remove = removed.map(|(id, _)| id);
                    } else if index < entries.len() {
                        let entry = entries.remove(index);
                        if entry.mapped {
                            safe_call(|| {
                                obs.on_diff(TimelineDiffKind::RemoveByItemId { item_id: entry.id })
                            });
                        }
                    }
                }
                VectorDiff::PopBack => {
                    if let Some(entry) = entries.pop() {
                        if entry.mapped {
                            safe_call(|| {
                                obs.on_diff(TimelineDiffKind::RemoveByItemId { item_id: entry.id })
                            });
                        }
                    }
                }
                VectorDiff::PopFront => {
                    if !entries.is_empty() {
                        let entry = entries.remove(0);
                        if entry.mapped {
                            safe_call(|| {
                                obs.on_diff(TimelineDiffKind::RemoveByItemId { item_id: entry.id })
                            });
                        }
                    }
                }
                VectorDiff::Truncate { length } => {
                    let keep = length.min(entries.len());
                    let removed: Vec<TimelineEntry> = entries.drain(keep..).collect();
                    for entry in removed {
                        if entry.mapped {
                            safe_call(|| {
                                obs.on_diff(TimelineDiffKind::RemoveByItemId { item_id: entry.id })
                            });
                        }
                    }
                }
                VectorDiff::Clear => {
                    entries.clear();
                    safe_call(|| obs.on_diff(TimelineDiffKind::Clear));
                }
                VectorDiff::Reset { values } => {
                    entries.clear();
                    let mut mapped = Vec::with_capacity(values.len());
                    for value in values.iter() {
                        let ev = map_timeline_item(value, room_id, &tl, me);
                        entries.push(TimelineEntry {
                            id: value.unique_id().0.to_string(),
                            mapped: ev.is_some(),
                        });
                        if let Some(ev) = ev {
                            mapped.push(ev);
                        }
                    }
                    safe_call(|| obs.on_diff(TimelineDiffKind::Reset { values: mapped }));
                }
            }
        }
    }
}

impl CoreClient {
    pub(crate) async fn drive_total_unread(&self, obs: Arc<dyn U64Observer>) {
        let stream = self.sdk.observe_total_unread_notifications(Duration::from_millis(250));
        futures_util::pin_mut!(stream);
        while let Some(count) = stream.next().await {
            safe_call(|| obs.on_update(count));
        }
    }

    pub(crate) async fn drive_account_data(&self, obs: Arc<dyn AccountDataObserver>) {
        use matrix_sdk::ruma::events::{
            GlobalAccountDataEvent,
            image_pack::rooms::ImagePackRoomsEventContent,
            invite_permission_config::InvitePermissionAction,
            media_preview_config::MediaPreviews,
        };

        let account = self.sdk.account();
        let Ok((initial_invites, invites)) = account.observe_invite_permission_config().await else {
            return;
        };
        let Ok((initial_previews, previews)) = account.observe_media_preview_config().await else {
            return;
        };
        if let Some(content) = initial_invites {
            emit_invite_blocked(&obs, &content.default_action);
        }
        if let Some(content) = initial_previews {
            emit_media_previews(&obs, content.media_previews.as_ref());
        }

        let image_pack_handler = self
            .sdk
            .observe_events::<GlobalAccountDataEvent<ImagePackRoomsEventContent>, ()>();
        let mut image_packs = image_pack_handler.subscribe();

        futures_util::pin_mut!(invites, previews);
        loop {
            tokio::select! {
                Some(content) = invites.next() => emit_invite_blocked(&obs, &content.default_action),
                Some(content) = previews.next() => emit_media_previews(&obs, content.media_previews.as_ref()),
                Some(_) = image_packs.next() => safe_call(|| obs.on_change("imagePackRooms".into(), String::new())),
                else => break,
            }
        }

        fn emit_invite_blocked(
            obs: &Arc<dyn AccountDataObserver>,
            action: &Option<InvitePermissionAction>,
        ) {
            let blocked = matches!(action, Some(InvitePermissionAction::Block));
            safe_call(|| obs.on_change("blockInvites".into(), blocked.to_string()));
        }

        fn emit_media_previews(obs: &Arc<dyn AccountDataObserver>, previews: Option<&MediaPreviews>) {
            let mode = match previews {
                Some(MediaPreviews::Off) => "Off",
                Some(MediaPreviews::Private) => "Private",
                _ => "On",
            };
            safe_call(|| obs.on_change("mediaPreviews".into(), mode.to_owned()));
        }
    }

    pub(crate) async fn drive_room_state_events(
        &self,
        room_id: &OwnedRoomId,
        event_type: String,
        obs: Arc<dyn RoomStateObserver>,
    ) {
        use matrix_sdk::ruma::events::StateEventType;
        let Some(room) = self.sdk.get_room(room_id) else {
            return;
        };
        let stream = room.subscribe_to_state_events(StateEventType::from(event_type.as_str()));
        futures_util::pin_mut!(stream);
        while let Some(result) = stream.next().await {
            match result {
                Ok(events) => {
                    let json = serde_json::to_string(&events).unwrap_or_else(|_| "[]".into());
                    safe_call(|| obs.on_state_events(room_id.to_string(), json.clone()));
                }
                Err(error) => warn!(room_id = %room_id, %error, "state event stream failed"),
            }
        }
    }

    pub(crate) async fn drive_room_retention(
        &self,
        room_id: &OwnedRoomId,
        obs: Arc<dyn RetentionObserver>,
    ) {
        let Some(room) = self.sdk.get_room(room_id) else {
            return;
        };
        let stream = room.subscribe_to_effective_retention();
        futures_util::pin_mut!(stream);
        while let Some(retention) = stream.next().await {
            let max_lifetime_ms = retention
                .as_ref()
                .and_then(|content| content.max_lifetime())
                .map(|duration| duration.as_millis().min(i64::MAX as u128) as i64);
            safe_call(|| obs.on_update(max_lifetime_ms));
        }
    }
}

struct TimelineEntry {
    id: String,
    mapped: bool,
}
