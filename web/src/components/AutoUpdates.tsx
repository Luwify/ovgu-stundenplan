import { useEffect, useState } from 'preact/hooks'
import type { UpdateStatus } from '../core'
import type { Model } from '../model'
import { plural, t } from '../i18n'
import { Switch } from './Editors'
import { Button, Dialog } from './ui'

/** "vor 5 Minuten" (the app's agoText); refreshed every minute while shown. */
export function useAgo(): (ms: number) => string {
  const [now, setNow] = useState(Date.now())
  useEffect(() => {
    const id = setInterval(() => setNow(Date.now()), 60_000)
    return () => clearInterval(id)
  }, [])
  return (ms) => {
    const minutes = Math.max(0, Math.floor((now - ms) / 60_000))
    const hours = Math.floor(minutes / 60)
    const days = Math.floor(hours / 24)
    if (minutes < 1) return t('ago_now')
    if (minutes < 60) return plural('ago_minutes', minutes)
    if (hours < 24) return plural('ago_hours', hours)
    return plural('ago_days', days)
  }
}

/**
 * Settings › "Automatische Updates" (the app's AutoUpdatesScreen): the two switches (off by default), what they do,
 * encryption and what the server sees, turning off and deleting, "Zugang zurücksetzen", the backup note.
 */
export function AutoUpdatesPage(props: { model: Model; onName: () => void; onClose: () => void }) {
  const m = props.model
  const sync = m.autoSync!
  const info = m.core.autoUpdates(m.stored.sync)
  const ago = useAgo()
  const [confirm, setConfirm] = useState<null | 'off' | 'reset'>(null)
  const [busy, setBusy] = useState(false)
  const run = (f: () => Promise<void>) => { setBusy(true); void f().finally(() => setBusy(false)) }

  const status = !info.send
    ? (!info.canSend ? t('auto_send_needs_name') : info.stopped ? t('auto_send_stopped') : null)
    : info.uploadFailures > 0 ? t('auto_send_failing')
    : !info.claimed ? t('auto_send_pending')
    : info.uploadedAt != null ? t('auto_send_uploaded', ago(info.uploadedAt))
    : null

  return (
    <Dialog title={t('auto_title')} onClose={props.onClose} wide>
      <p>{t('auto_intro')}</p>
      <section class="settings-section">
        <Switch
          label={t('auto_send')}
          hint={t('auto_send_hint')}
          checked={info.send}
          onChange={(on) => {
            if (!on) return setConfirm('off')
            if (!info.canSend) return props.onName()
            run(() => sync.enableSending())
          }}
        />
        {status && <p class="muted small" data-testid="auto-send-status">{status}</p>}
        {info.send && info.claimed && <p class="muted small">{t('auto_send_share_hint')}</p>}
        <Switch
          label={t('auto_receive')}
          hint={t('auto_receive_hint')}
          checked={info.receive}
          onChange={(on) => {
            m.core.setReceive(on)
            void m.commit().then(() => { if (on) return sync.checkNow() })
          }}
        />
        <p class="muted small">{info.friendsWithUpdates === 0 ? t('auto_receive_none') : plural('auto_receive_friends', info.friendsWithUpdates)}</p>
      </section>
      <section class="settings-section">
        <h3>{t('auto_privacy_title')}</h3>
        <p>{t('auto_privacy_e2e')}</p>
        <p class="muted">{t('auto_privacy_server')}</p>
        <p class="muted">{t('auto_privacy_keys')}</p>
      </section>
      <section class="settings-section">
        <h3>{t('auto_off_title')}</h3>
        <p>{t('auto_off_send')}</p>
        <p class="muted">{t('auto_off_receive')}</p>
        <p class="muted">{t('auto_off_friend')}</p>
      </section>
      <section class="settings-section">
        <h3>{t('auto_reset_title')}</h3>
        <p>{t('auto_reset_hint')}</p>
        <Button variant="tonal" disabled={!info.send || busy} onClick={() => setConfirm('reset')}>{t('auto_reset')}</Button>
      </section>
      <section class="settings-section">
        <h3>{t('auto_backup_title')}</h3>
        <p>{t('auto_backup_hint')}</p>
        <p class="muted">{t('auto_backup_two_devices')}</p>
      </section>
      {confirm === 'off' && (
        <Dialog
          title={t('auto_off_confirm_title')}
          onClose={() => setConfirm(null)}
          actions={<>
            <Button onClick={() => setConfirm(null)}>{t('cancel')}</Button>
            <Button variant="filled" onClick={() => { setConfirm(null); run(() => sync.disableSending()) }}>{t('auto_off_confirm_ok')}</Button>
          </>}
        >
          <p>{t('auto_off_confirm')}</p>
        </Dialog>
      )}
      {confirm === 'reset' && (
        <Dialog
          title={t('auto_reset_confirm_title')}
          onClose={() => setConfirm(null)}
          actions={<>
            <Button onClick={() => setConfirm(null)}>{t('cancel')}</Button>
            <Button variant="filled" onClick={() => { setConfirm(null); run(() => sync.resetAccess()) }}>{t('auto_reset')}</Button>
          </>}
        >
          <p>{t('auto_reset_confirm')}</p>
        </Dialog>
      )}
    </Dialog>
  )
}

/** Summary for the settings row. */
export function autoSummary(m: Model): string {
  const a = m.core.autoUpdates(m.stored.sync)
  return t(a.send && a.receive ? 'auto_summary_both' : a.send ? 'auto_summary_send' : a.receive ? 'auto_summary_receive' : 'auto_summary_off')
}

/** "Mit automatischen Updates" for one share of my plan. */
export function UpdatesSwitch(props: { checked: boolean; onChange: (on: boolean) => void }) {
  return <Switch label={t('share_with_updates')} hint={t('share_with_updates_hint')} checked={props.checked} onChange={props.onChange} />
}

/** Before a file share while sending is on: with or without my mailbox. */
export function ShareFileUpdates(props: { onShare: (withUpdates: boolean) => void; onClose: () => void }) {
  const [on, setOn] = useState(true)
  return (
    <Dialog
      title={t('share_file_title')}
      onClose={props.onClose}
      actions={<>
        <Button onClick={props.onClose}>{t('cancel')}</Button>
        <Button variant="filled" onClick={() => props.onShare(on)}>{t('share_file_send')}</Button>
      </>}
    >
      <UpdatesSwitch checked={on} onChange={setOn} />
    </Dialog>
  )
}

/** A friend's automatic updates in their details (the app's FriendUpdateStatus); null = the update-by-hand hint. */
export function FriendUpdateStatus(props: { status: UpdateStatus; checking: boolean; onCheck: () => void }) {
  const s = props.status
  const ago = useAgo()
  if (s.kind === 'NONE') return <p class="muted small">{t('friend_update_hint')}</p>
  if (s.kind === 'OFF') return <p class="muted small">{t('friend_updates_off')}</p>
  const line = s.kind === 'WAITING' ? t('friend_updates_waiting')
    : s.kind === 'OK' && s.updatedAt != null ? t('friend_updates_ok', ago(s.updatedAt))
    : s.kind === 'GONE' ? t('friend_updates_gone')
    : t('friend_updates_broken')
  return (
    <div class="friend-updates" data-testid="friend-updates" data-kind={s.kind}>
      <p class={s.kind === 'GONE' || s.kind === 'BROKEN' ? 'danger-text' : ''}>{line}</p>
      {s.lastCheck != null && <p class="muted small">{t('friend_updates_checked', ago(s.lastCheck))}</p>}
      <Button variant="text" disabled={props.checking} onClick={props.onCheck}>
        {t(props.checking ? 'friend_updates_checking' : 'friend_updates_check')}
      </Button>
    </div>
  )
}
