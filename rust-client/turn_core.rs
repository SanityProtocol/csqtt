use crate::{
    clock::Instant,
    stun_codec::{Class, Message},
};
use anyhow::{Context, Result, bail};
use hmac::{Hmac, Mac};
use md5::{Digest, Md5};
use sha1::Sha1;
use std::{
    collections::VecDeque,
    net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr},
    sync::{Arc, Mutex, MutexGuard},
    time::Duration,
};

pub(crate) const RESULT_BUFFER_TOO_SMALL: i32 = -2;
pub(crate) const RESULT_INVALID_ARGUMENT: i32 = -3;
pub(crate) const RESULT_CLOSED: i32 = -4;
pub(crate) const RESULT_NOT_CONTROL: i32 = -5;
pub(crate) const RESULT_TIMEOUT: i32 = -6;
pub(crate) const RESULT_AUTHENTICATION: i32 = -7;
pub(crate) const RESULT_PROTOCOL: i32 = -8;

pub(crate) const MAX_AUTH_ATTRIBUTE_LEN: usize = 256;

pub(crate) const EVENT_STATE: u32 = 1;
pub(crate) const EVENT_REQUEST_COMPLETE: u32 = 2;
pub(crate) const EVENT_CHANNEL_BOUND: u32 = 3;
pub(crate) const EVENT_RELAY_ADDRESS: u32 = 4;
pub(crate) const EVENT_CONTROL_OVERFLOW: u32 = 5;
pub(crate) const EVENT_FORCED_DESTROY: u32 = 7;
pub(crate) const EVENT_EVENT_OVERFLOW: u32 = 8;
pub(crate) const EVENT_STUN_RESPONSE_ERROR: u32 = 9;
pub(crate) const EVENT_CHANNEL_REBIND_EXHAUSTED: u32 = 10;

pub(crate) const METHOD_BINDING: u32 = 1;
pub(crate) const METHOD_ALLOCATE: u32 = 3;
pub(crate) const METHOD_REFRESH: u32 = 4;
pub(crate) const METHOD_CREATE_PERMISSION: u32 = 8;
pub(crate) const METHOD_CHANNEL_BIND: u32 = 9;

const STATE_NULL: u32 = 0;
const STATE_ALLOCATING: u32 = 3;
pub(crate) const STATE_READY: u32 = 4;
const STATE_DEALLOCATING: u32 = 5;
pub(crate) const STATE_DEALLOCATED: u32 = 6;
pub(crate) const STATE_DESTROYING: u32 = 7;

pub(crate) const AF_IPV4: u8 = 4;
pub(crate) const AF_IPV6: u8 = 6;

const ATTR_USERNAME: u16 = 0x0006;
const ATTR_MESSAGE_INTEGRITY: u16 = 0x0008;
const ATTR_ERROR_CODE: u16 = 0x0009;
const ATTR_CHANNEL_NUMBER: u16 = 0x000c;
const ATTR_LIFETIME: u16 = 0x000d;
const ATTR_XOR_PEER_ADDRESS: u16 = 0x0012;
const ATTR_REALM: u16 = 0x0014;
const ATTR_NONCE: u16 = 0x0015;
const ATTR_XOR_RELAYED_ADDRESS: u16 = 0x0016;
const ATTR_REQUESTED_ADDRESS_FAMILY: u16 = 0x0017;
const ATTR_REQUESTED_TRANSPORT: u16 = 0x0019;
/// VK's Android app (8.186) puts this attribute on its STUN Bindings alone: the 10-s keepalive to the TURN server and
/// every ICE check, never a TURN request. Here it rides the keepalive Binding only.
pub(crate) const ATTR_VK_STUN_CUSTOM: u16 = 0x8021;
pub(crate) const VK_STUN_CUSTOM_VALUE: [u8; 4] = [0xfc, 0x09, 0xb4, 0x6f];
#[cfg(test)]
const ATTR_FINGERPRINT: u16 = 0x8028;
const MAGIC_COOKIE: u32 = 0x2112_a442;
#[cfg(test)]
const FINGERPRINT_XOR: u32 = 0x5354_554e;
/// libwebrtc's transaction id (rtc::CreateRandomString): 12 characters of the base64 alphabet, what every request of
/// Chrome's and of VK's app carries.
const TRANSACTION_ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
const CONTROL_CAPACITY: usize = 16;
const EVENT_CAPACITY: usize = 64;
const INITIAL_RTO: Duration = Duration::from_millis(200);
const MAX_RTO: Duration = Duration::from_millis(1600);
const MAX_TRANSMISSIONS: u8 = 7;
const STREAM_TRANSACTION_TIMEOUT: Duration = Duration::from_secs(12);
/// RFC 8656's default lifetime, the one VK's relays grant (LIFETIME 600 in every answer). Nothing asks for a lifetime:
/// libwebrtc's Allocate and Refresh carry none, so the relay's default is read from its answer; this is used only when
/// an answer names none.
const DEFAULT_ALLOCATION_LIFETIME_SECS: u32 = 600;
/// A relay keeps a permission 300 s; libwebrtc asks again a minute before that, 240 s after it asked (Chrome 155 every
/// 240.0 s on the wire).
const PERMISSION_REFRESH: Duration = Duration::from_secs(240);
/// ... and binds the channel again 240 s after the relay's answer to the last ChannelBind, on a timer of its own: every
/// 240 s plus a round trip on the wire (Chrome 155 every 240.08 s).
const CHANNEL_REFRESH: Duration = Duration::from_secs(240);
/// A STUN Binding to the TURN server every 10 s, the next one 10 s after the answer (Chrome every 10.08 s, VK's app
/// every 10.1 s): it keeps the NAT in front of the phone open for the relay's answers and data.
const KEEPALIVE_INTERVAL: Duration = Duration::from_secs(10);
const MAINTENANCE_RETRY_BASE: Duration = Duration::from_secs(1);
const MAINTENANCE_RETRY_MAX: Duration = Duration::from_secs(30);
const MAX_CHANNEL_MAINTENANCE_FAILURES: u8 = 4;
const MAX_NONCE_RETRIES: u8 = 3;
const CHANNEL_NUMBER: u16 = 0x4000;
/// Two keepalives missed (the phone slept, §1.9): the relay, or the NAT in front of the phone, may have forgotten the
/// allocation. It is asked at once, and its silence or refusal ends the allocation instead of being retried — but for a
/// CreatePermission it refuses, which is asked once more (complete_failure).
const UNVERIFIED_AFTER: Duration = Duration::from_secs(20);
/// The check after such a silence is given up after 3 s (sent at 0, 0.2, 0.6 and 1.4 s), not the 7.8 s of a request to a
/// relay known to be there: when the relay is gone, whoever woke the phone waits that long for the streams to be remade.
const UNVERIFIED_TRANSMISSIONS: u8 = 4;

#[derive(Clone, Copy, Eq, PartialEq)]
pub(crate) enum TurnControlTransport {
    Datagram,
    Stream,
}

#[derive(Clone, Copy, Debug)]
pub(crate) struct CsqttTurnProfile {
    pub(crate) permission_refresh: Duration,
    pub(crate) channel_refresh: Duration,
    pub(crate) keepalive_interval: Duration,
    pub(crate) max_nonce_retries: u8,
}

impl CsqttTurnProfile {
    /// The TURN control plane of libwebrtc, which Chrome 155 and VK's Android app 8.186 agree on (the allocation's own
    /// refresh follows the lifetime the relay grants: `allocation_refresh_after`).
    pub(crate) const LIBWEBRTC: Self = Self {
        permission_refresh: PERMISSION_REFRESH,
        channel_refresh: CHANNEL_REFRESH,
        keepalive_interval: KEEPALIVE_INTERVAL,
        max_nonce_retries: MAX_NONCE_RETRIES,
    };
}

#[used]
static CORE_IMPLEMENTATION: [u8; 26] = *b"CSQTT_RUST_TURN_SANS_IO_V1";

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(crate) struct NativeAddress {
    pub(crate) family: u8,
    pub(crate) reserved: u8,
    pub(crate) port: u16,
    pub(crate) ip: [u8; 16],
}

impl NativeAddress {
    fn from_socket_addr(address: SocketAddr) -> Self {
        let mut result = Self {
            family: if address.is_ipv4() { AF_IPV4 } else { AF_IPV6 },
            port: address.port(),
            ..Self::default()
        };
        match address.ip() {
            IpAddr::V4(ip) => result.ip[..4].copy_from_slice(&ip.octets()),
            IpAddr::V6(ip) => result.ip.copy_from_slice(&ip.octets()),
        }
        result
    }

    pub(crate) fn to_socket_addr(self) -> Result<SocketAddr> {
        let ip = match self.family {
            AF_IPV4 => IpAddr::V4(Ipv4Addr::new(
                self.ip[0], self.ip[1], self.ip[2], self.ip[3],
            )),
            AF_IPV6 => IpAddr::V6(Ipv6Addr::from(self.ip)),
            value => bail!("TURN core returned address family {value}"),
        };
        Ok(SocketAddr::new(ip, self.port))
    }
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
pub(crate) struct NativeEvent {
    pub(crate) kind: u32,
    pub(crate) method: u32,
    pub(crate) status: i32,
    pub(crate) stun_code: i32,
    pub(crate) state: u32,
    pub(crate) previous_state: u32,
    pub(crate) dropped: u32,
    pub(crate) channel: u16,
    pub(crate) reserved: u16,
    pub(crate) address: NativeAddress,
}

#[derive(Clone, Copy, Eq, PartialEq)]
enum Operation {
    Allocate,
    Refresh,
    Deallocate,
    Permission,
    Channel,
}

impl Operation {
    fn method(self) -> u32 {
        match self {
            Self::Allocate => METHOD_ALLOCATE,
            Self::Refresh | Self::Deallocate => METHOD_REFRESH,
            Self::Permission => METHOD_CREATE_PERMISSION,
            Self::Channel => METHOD_CHANNEL_BIND,
        }
    }
}

struct Pending {
    operation: Operation,
    transaction: [u8; 12],
    packet: Vec<u8>,
    /// The first transmission: a granted permission is asked again PERMISSION_REFRESH after it.
    sent: Instant,
    next_attempt: Instant,
    rto: Duration,
    transmissions: u8,
    nonce_retries: u8,
    authenticated: bool,
}

struct Control {
    packet: Vec<u8>,
    destination: SocketAddr,
}

struct Inner {
    server: SocketAddr,
    peer: SocketAddr,
    username: Arc<str>,
    password: Arc<str>,
    realm: Option<Vec<u8>>,
    nonce: Option<Vec<u8>>,
    key: Option<[u8; 16]>,
    state: u32,
    relay: Option<SocketAddr>,
    channel: Option<u16>,
    controls: VecDeque<Control>,
    events: VecDeque<NativeEvent>,
    pending: Vec<Pending>,
    allocation_refresh: Option<Instant>,
    allocation_expires_at: Option<Instant>,
    permission_refresh: Option<Instant>,
    channel_refresh: Option<Instant>,
    permission_retry: Option<Instant>,
    channel_retry: Option<Instant>,
    refresh_failures: u8,
    permission_failures: u8,
    channel_failures: u8,
    keepalive: Option<Instant>,
    /// The keepalive Binding sent last and not yet answered: its answer moves the next one to 10 s after it.
    /// Card p3-ice-in-channel: whose client the keepalive looks like (VK's app: 0x8021; a browser: a bare Binding)
    look: crate::ice::Look,
    keepalive_transaction: Option<[u8; 12]>,
    /// The last look at the deadlines: a long way back means nothing was sent meanwhile.
    last_poll: Option<Instant>,
    /// Set by such a silence, until the relay grants a request of this allocation.
    unverified: bool,
    /// A CreatePermission the relay refused in that doubt was asked once more, and has not succeeded since.
    permission_refused_in_doubt: bool,
    shutting_down: bool,
    destroyed: bool,
    profile: CsqttTurnProfile,
    transport: TurnControlTransport,
}

pub(crate) struct NativeCore {
    inner: Mutex<Inner>,
}

impl NativeCore {
    #[cfg(test)]
    pub(crate) fn create(
        server: SocketAddr,
        username: &str,
        password: &str,
        peer: SocketAddr,
    ) -> Result<Arc<Self>> {
        Self::create_with_profile(
            server,
            username,
            password,
            peer,
            CsqttTurnProfile::LIBWEBRTC,
        )
    }

    #[cfg(test)]
    pub(crate) fn create_with_profile(
        server: SocketAddr,
        username: &str,
        password: &str,
        peer: SocketAddr,
        profile: CsqttTurnProfile,
    ) -> Result<Arc<Self>> {
        Self::create_with_profile_and_transport(
            server,
            username,
            password,
            peer,
            profile,
            TurnControlTransport::Datagram,
        )
    }

    pub(crate) fn create_with_transport(
        server: SocketAddr,
        username: &str,
        password: &str,
        peer: SocketAddr,
        transport: TurnControlTransport,
    ) -> Result<Arc<Self>> {
        Self::create_with_profile_and_transport(
            server,
            username,
            password,
            peer,
            CsqttTurnProfile::LIBWEBRTC,
            transport,
        )
    }

    fn create_with_profile_and_transport(
        server: SocketAddr,
        username: &str,
        password: &str,
        peer: SocketAddr,
        profile: CsqttTurnProfile,
        transport: TurnControlTransport,
    ) -> Result<Arc<Self>> {
        if server.port() == 0 || peer.port() == 0 {
            bail!(
                "TURN core create: {}",
                native_status_text(RESULT_INVALID_ARGUMENT)
            );
        }
        if username.is_empty()
            || username.len() > 512
            || password.is_empty()
            || password.len() > 512
        {
            bail!(
                "TURN core create: {}",
                native_status_text(RESULT_INVALID_ARGUMENT)
            );
        }
        Ok(Arc::new(Self {
            inner: Mutex::new(Inner {
                server,
                peer,
                username: Arc::from(username),
                password: Arc::from(password),
                realm: None,
                nonce: None,
                key: None,
                state: STATE_NULL,
                relay: None,
                channel: None,
                controls: VecDeque::with_capacity(CONTROL_CAPACITY),
                events: VecDeque::with_capacity(EVENT_CAPACITY),
                pending: Vec::with_capacity(4),
                allocation_refresh: None,
                allocation_expires_at: None,
                permission_refresh: None,
                channel_refresh: None,
                permission_retry: None,
                channel_retry: None,
                refresh_failures: 0,
                permission_failures: 0,
                channel_failures: 0,
                keepalive: None,
                look: crate::ice::Look::Vk,
                keepalive_transaction: None,
                last_poll: None,
                unverified: false,
                permission_refused_in_doubt: false,
                shutting_down: false,
                destroyed: false,
                profile,
                transport,
            }),
        }))
    }

    /// The stream's first word to the TURN server, as libwebrtc's on a shared socket: a Binding, the start of the 10-s
    /// keepalive series (over TCP and TLS nothing: the connection is kept by TCP's own keepalive).
    /// Card p3-ice-in-channel: the call service whose client this allocation looks like, before its keepalive starts.
    pub(crate) fn set_look(&self, look: crate::ice::Look) {
        self.lock().look = look;
    }

    pub(crate) fn start_keepalive(&self) -> Result<()> {
        let mut inner = self.lock();
        inner.require_open("TURN keepalive start")?;
        if inner.state != STATE_NULL || inner.keepalive.is_some() {
            bail!(
                "TURN keepalive start: {}",
                native_status_text(RESULT_INVALID_ARGUMENT)
            );
        }
        inner.keepalive = Some(Instant::now() + inner.profile.keepalive_interval);
        inner.queue_keepalive();
        Ok(())
    }

    pub(crate) fn start_allocation(&self) -> Result<()> {
        let mut inner = self.lock();
        inner.require_open("TURN Allocate start")?;
        if inner.state != STATE_NULL {
            bail!(
                "TURN Allocate start: {}",
                native_status_text(RESULT_INVALID_ARGUMENT)
            );
        }
        inner.set_state(STATE_ALLOCATING);
        inner.start_operation(Operation::Allocate, false, 0)?;
        Ok(())
    }

    pub(crate) fn start_channel(&self) -> Result<()> {
        let mut inner = self.lock();
        inner.require_ready("TURN ChannelBind start")?;
        inner.start_operation(Operation::Channel, true, 0)?;
        Ok(())
    }

    pub(crate) fn start_permission(&self) -> Result<()> {
        let mut inner = self.lock();
        inner.require_ready("TURN CreatePermission start")?;
        inner.start_operation(Operation::Permission, true, 0)?;
        Ok(())
    }

    /// Card p3-ice-in-channel (plan §3.3): `data` (a stream's check) to the peer in a Send indication, as VK's app sends
    /// its first checks before a channel is bound: `XOR-PEER-ADDRESS DATA`, unsigned, a drawn id.
    pub(crate) fn send_indication(&self, data: &[u8]) -> Result<()> {
        let mut inner = self.lock();
        inner.require_ready("TURN Send indication")?;
        let packet = crate::ice::send_indication(&transaction_id(), inner.peer, data);
        inner.queue_packet(packet);
        Ok(())
    }

    pub(crate) fn input_stun(&self, packet: &[u8]) -> i32 {
        let message = match Message::decode(packet) {
            Ok(message) => message,
            Err(_) => return RESULT_INVALID_ARGUMENT,
        };
        if !matches!(message.class(), Class::Success | Class::Error) {
            return RESULT_NOT_CONTROL;
        }
        if message.fingerprint_valid() == Some(false) {
            return RESULT_INVALID_ARGUMENT;
        }
        let transaction = message.transaction();
        let method = u32::from(message.method());
        let mut inner = self.lock();
        if method == METHOD_BINDING && inner.keepalive_transaction == Some(transaction) {
            // the TURN server answered the keepalive: the next one 10 s after this answer, as libwebrtc's
            inner.keepalive_transaction = None;
            if message.class() == Class::Success && inner.keepalive.is_some() {
                inner.keepalive = Some(Instant::now() + inner.profile.keepalive_interval);
            }
            return 0;
        }
        let Some(index) = inner.pending.iter().position(|pending| {
            pending.transaction == transaction && pending.operation.method() == method
        }) else {
            return RESULT_NOT_CONTROL;
        };
        let authenticated = inner.pending[index].authenticated;
        let must_verify = (authenticated || error_code(&message) == Some(437))
            && response_requires_integrity(&message);
        if must_verify && !verify_integrity(packet, &message, inner.key.as_ref()) {
            if message.class() == Class::Error
                && let Some(code) = error_code(&message)
            {
                let state = inner.state;
                inner.push_event(NativeEvent {
                    kind: EVENT_STUN_RESPONSE_ERROR,
                    method,
                    status: RESULT_AUTHENTICATION,
                    stun_code: i32::from(code),
                    state,
                    ..NativeEvent::default()
                });
            }
            return RESULT_AUTHENTICATION;
        }
        let pending = inner.pending.remove(index);
        inner.remove_queued_transaction(transaction);
        let now = Instant::now();
        if message.class() == Class::Success && !authenticated {
            inner.complete_failure(pending.operation, RESULT_AUTHENTICATION, 0, now);
            return RESULT_AUTHENTICATION;
        }
        if message.class() == Class::Error {
            let code = error_code(&message).unwrap_or(0);
            let state = inner.state;
            if code == 0 {
                inner.push_event(NativeEvent {
                    kind: EVENT_STUN_RESPONSE_ERROR,
                    method,
                    status: RESULT_PROTOCOL,
                    stun_code: 0,
                    state,
                    ..NativeEvent::default()
                });
                inner.complete_failure(pending.operation, RESULT_PROTOCOL, 0, now);
                return 0;
            }
            if requires_allocation_recreate(pending.operation, code) {
                inner.push_event(NativeEvent {
                    kind: EVENT_STUN_RESPONSE_ERROR,
                    method,
                    status: 0,
                    stun_code: i32::from(code),
                    state,
                    ..NativeEvent::default()
                });
                inner.destroy_allocation(pending.operation, RESULT_PROTOCOL, i32::from(code));
                return 0;
            }
            let realm = message
                .attribute(ATTR_REALM)
                .map(|attribute| attribute.value.to_vec())
                .or_else(|| (code == 438).then(|| inner.realm.clone()).flatten());
            let nonce = message
                .attribute(ATTR_NONCE)
                .map(|attribute| attribute.value.to_vec());
            if matches!(code, 401 | 438)
                && pending.nonce_retries < inner.profile.max_nonce_retries
                && let (Some(realm), Some(nonce)) = (realm, nonce)
                && realm.len() <= MAX_AUTH_ATTRIBUTE_LEN
                && nonce.len() <= MAX_AUTH_ATTRIBUTE_LEN
            {
                inner.set_auth(realm, nonce);
                if inner
                    .start_operation(pending.operation, true, pending.nonce_retries + 1)
                    .is_ok()
                {
                    return 0;
                }
            }
            inner.push_event(NativeEvent {
                kind: EVENT_STUN_RESPONSE_ERROR,
                method,
                status: 0,
                stun_code: i32::from(code),
                state,
                ..NativeEvent::default()
            });
            inner.complete_failure(pending.operation, RESULT_PROTOCOL, i32::from(code), now);
            return 0;
        }
        let result = inner.complete_success(pending.operation, &message, pending.sent, now);
        if result.is_err() {
            inner.complete_failure(pending.operation, RESULT_PROTOCOL, 0, now);
            return RESULT_PROTOCOL;
        }
        if let Some(nonce) = message.attribute(ATTR_NONCE)
            && nonce.value.len() <= MAX_AUTH_ATTRIBUTE_LEN
            && let Some(realm) = inner.realm.clone()
        {
            inner.set_auth(realm, nonce.value.to_vec());
        }
        0
    }

    pub(crate) fn poll(&self) -> Result<Option<Duration>> {
        let now = Instant::now();
        let mut inner = self.lock();
        if inner.destroyed {
            return Ok(None);
        }
        let silence = inner
            .last_poll
            .replace(now)
            .map_or(Duration::ZERO, |last| now.saturating_duration_since(last));
        if silence >= UNVERIFIED_AFTER && !inner.shutting_down && inner.state == STATE_READY {
            inner.unverified = true;
            inner.allocation_refresh = Some(now);
        }
        inner.expire_transactions(now);
        if !inner.shutting_down
            && inner.state == STATE_READY
            && inner
                .allocation_expires_at
                .is_some_and(|deadline| now >= deadline)
        {
            inner.destroy_allocation(Operation::Refresh, RESULT_TIMEOUT, 0);
        }
        if !inner.shutting_down && inner.state == STATE_READY {
            if inner
                .allocation_refresh
                .is_some_and(|deadline| now >= deadline)
                && !inner.has_operation(Operation::Refresh)
            {
                inner.allocation_refresh = None;
                inner.start_operation(Operation::Refresh, true, 0)?;
            }
            // each on a timer of its own, as libwebrtc's: a due refresh is taken off its timer even when a request of
            // the kind is still out, whose answer arms the next one (a deadline left behind would be looked at again
            // every millisecond)
            let permission_due = inner
                .permission_refresh
                .is_some_and(|deadline| now >= deadline);
            let permission_retry_due = inner
                .permission_retry
                .is_some_and(|deadline| now >= deadline);
            if permission_due {
                inner.permission_refresh = None;
            }
            if (permission_due || permission_retry_due) && !inner.has_operation(Operation::Permission) {
                inner.permission_retry = None;
                inner.start_operation(Operation::Permission, true, 0)?;
            }
            let channel_due = inner.channel_refresh.is_some_and(|deadline| now >= deadline);
            let channel_retry_due = inner.channel_retry.is_some_and(|deadline| now >= deadline);
            if channel_due {
                inner.channel_refresh = None;
            }
            if (channel_due || channel_retry_due) && !inner.has_operation(Operation::Channel) {
                inner.channel_retry = None;
                inner.start_operation(Operation::Channel, true, 0)?;
            }
        }
        // the keepalive Binding goes whatever else this look sends, from the stream's start to its release
        if !inner.shutting_down && inner.keepalive.is_some_and(|deadline| now >= deadline) {
            inner.keepalive = Some(now + inner.profile.keepalive_interval);
            inner.queue_keepalive();
        }
        Ok(inner.next_deadline().map(|deadline| {
            deadline
                .saturating_duration_since(now)
                .max(Duration::from_millis(1))
        }))
    }

    pub(crate) fn pull_control(
        &self,
        buffer: &mut [u8; 2048],
    ) -> Result<Option<(usize, SocketAddr)>> {
        let mut inner = self.lock();
        while let Some(control) = inner.controls.pop_front() {
            if control.packet.len() > buffer.len() {
                continue;
            }
            buffer[..control.packet.len()].copy_from_slice(&control.packet);
            return Ok(Some((control.packet.len(), control.destination)));
        }
        Ok(None)
    }

    pub(crate) fn pull_event(&self) -> Result<Option<NativeEvent>> {
        Ok(self.lock().events.pop_front())
    }

    pub(crate) fn relay_address(&self) -> Result<SocketAddr> {
        self.lock().relay.context("TURN relay address: unavailable")
    }

    pub(crate) fn graceful_shutdown(&self) -> Result<()> {
        let mut inner = self.lock();
        if inner.destroyed || inner.shutting_down {
            return Ok(());
        }
        inner.shutting_down = true;
        inner.channel = None;
        inner.permission_refresh = None;
        inner.channel_refresh = None;
        inner.permission_retry = None;
        inner.channel_retry = None;
        inner.keepalive = None;
        inner.keepalive_transaction = None;
        inner.controls.clear();
        if inner.state == STATE_READY
            || (inner.state == STATE_DESTROYING && inner.allocation_expires_at.is_some())
        {
            inner.pending.clear();
            inner.set_state(STATE_DEALLOCATING);
            inner.start_operation(Operation::Deallocate, true, 0)?;
        } else if inner.state != STATE_ALLOCATING {
            inner.pending.clear();
        }
        Ok(())
    }

    pub(crate) fn force_destroy(&self, status: i32) {
        let mut inner = self.lock();
        if inner.destroyed {
            return;
        }
        inner.destroyed = true;
        inner.controls.clear();
        inner.pending.clear();
        inner.set_state(STATE_DESTROYING);
        inner.push_event(NativeEvent {
            kind: EVENT_FORCED_DESTROY,
            status,
            state: STATE_DESTROYING,
            ..NativeEvent::default()
        });
    }

    fn lock(&self) -> MutexGuard<'_, Inner> {
        self.inner
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

impl Drop for NativeCore {
    fn drop(&mut self) {
        let inner = self
            .inner
            .get_mut()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        inner.controls.clear();
        inner.pending.clear();
    }
}

impl Inner {
    fn require_open(&self, operation: &str) -> Result<()> {
        if self.destroyed || self.shutting_down {
            bail!("{operation}: {}", native_status_text(RESULT_CLOSED));
        }
        Ok(())
    }

    fn require_ready(&self, operation: &str) -> Result<()> {
        self.require_open(operation)?;
        if self.state != STATE_READY {
            bail!(
                "{operation}: {}",
                native_status_text(RESULT_INVALID_ARGUMENT)
            );
        }
        Ok(())
    }

    fn set_state(&mut self, state: u32) {
        if self.state == state {
            return;
        }
        let previous_state = self.state;
        self.state = state;
        self.push_event(NativeEvent {
            kind: EVENT_STATE,
            state,
            previous_state,
            ..NativeEvent::default()
        });
    }

    fn set_auth(&mut self, realm: Vec<u8>, nonce: Vec<u8>) {
        let mut digest = Md5::new();
        digest.update(self.username.as_bytes());
        digest.update(b":");
        digest.update(&realm);
        digest.update(b":");
        digest.update(self.password.as_bytes());
        self.key = Some(digest.finalize().into());
        self.realm = Some(realm);
        self.nonce = Some(nonce);
    }

    fn start_operation(
        &mut self,
        operation: Operation,
        authenticated: bool,
        nonce_retries: u8,
    ) -> Result<()> {
        if self.has_operation(operation) {
            if operation == Operation::Channel
                && let Some(pending) = self
                    .pending
                    .iter()
                    .find(|pending| pending.operation == operation)
            {
                self.queue_packet(pending.packet.clone());
            }
            return Ok(());
        }
        if authenticated && (self.realm.is_none() || self.nonce.is_none() || self.key.is_none()) {
            bail!("TURN authentication state is incomplete");
        }
        let transaction = transaction_id();
        let packet = self.build_request(operation, transaction, authenticated)?;
        self.push_control(packet.clone());
        let sent = Instant::now();
        self.pending.push(Pending {
            operation,
            transaction,
            packet,
            sent,
            next_attempt: sent + self.transaction_timeout(),
            rto: INITIAL_RTO,
            transmissions: 1,
            nonce_retries,
            authenticated,
        });
        Ok(())
    }

    fn build_request(
        &self,
        operation: Operation,
        transaction: [u8; 12],
        authenticated: bool,
    ) -> Result<Vec<u8>> {
        // libwebrtc's requests, attribute for attribute (Chrome 155 and VK's Android app 8.186 send the same): no
        // FINGERPRINT, no 0x8021, no lifetime asked for; the method's own attributes, then USERNAME REALM NONCE and
        // MESSAGE-INTEGRITY
        let mut builder = MessageBuilder::with_transaction(operation.method() as u16, transaction);
        match operation {
            Operation::Allocate => {
                builder = builder.attribute(ATTR_REQUESTED_TRANSPORT, &[17, 0, 0, 0]);
                // a relay gives an IPv4 address unless asked for another (RFC 6156 §4.2), so an IPv6 server is asked for
                // in words; libwebrtc gets one by talking to the relay over IPv6, which this socket to an IPv4 relay
                // cannot
                if self.peer.is_ipv6() {
                    builder = builder.attribute(ATTR_REQUESTED_ADDRESS_FAMILY, &[2, 0, 0, 0]);
                }
            }
            Operation::Refresh => {}
            Operation::Deallocate => {
                builder = builder.attribute(ATTR_LIFETIME, &0u32.to_be_bytes());
            }
            Operation::Permission => {
                builder = builder.xor_address(ATTR_XOR_PEER_ADDRESS, self.peer);
            }
            Operation::Channel => {
                builder = builder
                    .attribute(ATTR_CHANNEL_NUMBER, &[0x40, 0, 0, 0])
                    .xor_address(ATTR_XOR_PEER_ADDRESS, self.peer);
            }
        }
        if authenticated {
            builder = builder
                .attribute(ATTR_USERNAME, self.username.as_bytes())
                .attribute(ATTR_REALM, self.realm.as_deref().unwrap_or_default())
                .attribute(ATTR_NONCE, self.nonce.as_deref().unwrap_or_default());
            builder.finish_authenticated_request(
                self.key
                    .as_ref()
                    .context("TURN authentication key missing")?,
            )
        } else {
            builder.finish_request()
        }
    }

    fn has_operation(&self, operation: Operation) -> bool {
        self.pending
            .iter()
            .any(|pending| pending.operation == operation)
    }

    fn push_control(&mut self, packet: Vec<u8>) {
        self.queue_packet(packet);
    }

    /// VK's Android app's keepalive: a 28-byte Binding to the TURN server carrying 0x8021 alone, no FINGERPRINT, from the
    /// socket that carries the media (the app's media socket; here the allocation's, which carries the stream). Over TCP
    /// and TLS nothing goes (the 10-s tick stays: it is the core's look at its deadlines, see UNVERIFIED_AFTER).
    fn queue_keepalive(&mut self) {
        if self.transport != TurnControlTransport::Datagram {
            return;
        }
        let transaction = transaction_id();
        // card p3-ice-in-channel: a browser's keepalive (VK Teams', Dion's guests) is a bare 20-byte Binding (Chrome 155,
        // M1), VK's app's carries 0x8021
        let builder = MessageBuilder::with_transaction(METHOD_BINDING as u16, transaction);
        let builder = if self.look.browser() {
            builder
        } else {
            builder.attribute(ATTR_VK_STUN_CUSTOM, &VK_STUN_CUSTOM_VALUE)
        };
        let Ok(packet) = builder.finish_request() else {
            return;
        };
        self.keepalive_transaction = Some(transaction);
        self.queue_packet(packet);
    }

    fn transaction_timeout(&self) -> Duration {
        match self.transport {
            TurnControlTransport::Datagram => INITIAL_RTO,
            TurnControlTransport::Stream => STREAM_TRANSACTION_TIMEOUT,
        }
    }

    fn queue_packet(&mut self, packet: Vec<u8>) {
        if self.controls.len() == CONTROL_CAPACITY {
            self.controls.pop_front();
            self.push_event(NativeEvent {
                kind: EVENT_CONTROL_OVERFLOW,
                status: RESULT_BUFFER_TOO_SMALL,
                dropped: 1,
                ..NativeEvent::default()
            });
        }
        self.controls.push_back(Control {
            packet,
            destination: self.server,
        });
    }

    fn push_event(&mut self, event: NativeEvent) {
        if self.events.len() == EVENT_CAPACITY {
            self.events.pop_front();
            self.events.push_back(NativeEvent {
                kind: EVENT_EVENT_OVERFLOW,
                status: RESULT_BUFFER_TOO_SMALL,
                dropped: 1,
                ..NativeEvent::default()
            });
            return;
        }
        self.events.push_back(event);
    }

    fn remove_queued_transaction(&mut self, transaction: [u8; 12]) {
        self.controls
            .retain(|control| control.packet.get(8..20) != Some(transaction.as_slice()));
    }

    fn expire_transactions(&mut self, now: Instant) {
        let transmissions = if self.unverified {
            UNVERIFIED_TRANSMISSIONS
        } else {
            MAX_TRANSMISSIONS
        };
        let mut index = 0;
        while index < self.pending.len() {
            if now < self.pending[index].next_attempt {
                index += 1;
                continue;
            }
            if self.pending[index].transmissions >= transmissions {
                let pending = self.pending.remove(index);
                self.remove_queued_transaction(pending.transaction);
                self.complete_failure(pending.operation, RESULT_TIMEOUT, 0, now);
                continue;
            }
            if self.transport == TurnControlTransport::Stream {
                let pending = self.pending.remove(index);
                self.remove_queued_transaction(pending.transaction);
                self.complete_failure(pending.operation, RESULT_TIMEOUT, 0, now);
                continue;
            }
            let packet = self.pending[index].packet.clone();
            self.queue_packet(packet);
            let pending = &mut self.pending[index];
            pending.transmissions += 1;
            pending.rto = pending.rto.saturating_mul(2).min(MAX_RTO);
            pending.next_attempt = now + pending.rto;
            index += 1;
        }
    }

    fn complete_success(
        &mut self,
        operation: Operation,
        message: &Message<'_>,
        sent: Instant,
        now: Instant,
    ) -> Result<()> {
        match operation {
            Operation::Allocate => {
                let relay = decode_xor_address(
                    message
                        .attribute(ATTR_XOR_RELAYED_ADDRESS)
                        .context("TURN Allocate response has no relayed address")?
                        .value,
                    &message.transaction(),
                )?;
                if relay.is_ipv4() != self.peer.is_ipv4() || relay.port() == 0 {
                    bail!("TURN Allocate response has invalid relayed address");
                }
                let lifetime =
                    attribute_u32(message, ATTR_LIFETIME).unwrap_or(DEFAULT_ALLOCATION_LIFETIME_SECS);
                if lifetime == 0 {
                    bail!("TURN Allocate response lifetime is zero");
                }
                self.relay = Some(relay);
                self.allocation_refresh = Some(now + allocation_refresh_after(lifetime));
                self.allocation_expires_at = Some(now + Duration::from_secs(u64::from(lifetime)));
                self.refresh_failures = 0;
                // the series begun with the stream's first Binding goes on; a TCP stream's tick starts here
                if self.keepalive.is_none() {
                    self.keepalive = Some(now + self.profile.keepalive_interval);
                }
                self.push_event(NativeEvent {
                    kind: EVENT_RELAY_ADDRESS,
                    address: NativeAddress::from_socket_addr(relay),
                    ..NativeEvent::default()
                });
                if self.shutting_down {
                    self.set_state(STATE_DEALLOCATING);
                    self.start_operation(Operation::Deallocate, true, 0)?;
                    return Ok(());
                }
                self.set_state(STATE_READY);
                self.complete(operation, 0, 0);
            }
            Operation::Refresh => {
                let lifetime =
                    attribute_u32(message, ATTR_LIFETIME).unwrap_or(DEFAULT_ALLOCATION_LIFETIME_SECS);
                if lifetime == 0 {
                    bail!("TURN Refresh response lifetime is zero");
                }
                self.allocation_refresh = Some(now + allocation_refresh_after(lifetime));
                self.allocation_expires_at = Some(now + Duration::from_secs(u64::from(lifetime)));
                self.refresh_failures = 0;
                self.unverified = false;
                self.complete(operation, 0, 0);
            }
            Operation::Deallocate => {
                if attribute_u32(message, ATTR_LIFETIME).unwrap_or(0) != 0 {
                    bail!("TURN deallocation response lifetime is not zero");
                }
                self.relay = None;
                self.allocation_refresh = None;
                self.allocation_expires_at = None;
                self.complete(operation, 0, 0);
                self.set_state(STATE_DEALLOCATED);
            }
            Operation::Permission => {
                self.permission_failures = 0;
                self.permission_refused_in_doubt = false;
                self.unverified = false;
                self.permission_refresh = Some(sent + self.profile.permission_refresh);
                self.complete(operation, 0, 0);
            }
            Operation::Channel => {
                self.channel = Some(CHANNEL_NUMBER);
                self.channel_failures = 0;
                self.unverified = false;
                self.channel_refresh = Some(now + self.profile.channel_refresh);
                self.push_event(NativeEvent {
                    kind: EVENT_CHANNEL_BOUND,
                    channel: CHANNEL_NUMBER,
                    address: NativeAddress::from_socket_addr(self.peer),
                    ..NativeEvent::default()
                });
                self.complete(operation, 0, 0);
            }
        }
        Ok(())
    }

    fn complete_failure(
        &mut self,
        operation: Operation,
        status: i32,
        stun_code: i32,
        now: Instant,
    ) {
        // In doubt after a sleep a request that fails ends the allocation at once (§1.9) — but for a CreatePermission
        // the relay refused with a code of its own, once. That is an answer: the relay heard the request, and it speaks
        // of the request, not of the allocation (437 does, and never comes here). It is asked once more, a second
        // later; the doubt stays, and the Refresh sent in the same poll is still the verdict: its answer ends the
        // doubt, its 437 or its silence ends the allocation. Refused again before it has succeeded, in doubt or out
        // of it, it ends the allocation as it did: whether the relay's refusal passes is not known, and a stream left
        // without its permission would stall, where one that ended is made again on demand. (A phone's morning,
        // 2026-11-27: right after a sleep the VK relay answered four CreatePermissions with 400, and each ended its
        // stream.)
        let refused = operation == Operation::Permission && stun_code != 0;
        if refused && self.permission_refused_in_doubt {
            self.destroy_allocation(operation, status, stun_code);
            return;
        }
        let once_more = refused && self.unverified;
        if matches!(
            operation,
            Operation::Refresh | Operation::Permission | Operation::Channel
        ) && self.state == STATE_READY
            && (!self.unverified || once_more)
            && self
                .allocation_expires_at
                .is_some_and(|deadline| now < deadline)
        {
            self.permission_refused_in_doubt |= once_more;
            self.complete(operation, status, stun_code);
            if self.schedule_maintenance_retry(operation, now) {
                // a second later whatever went before: failures counted while awake do not stretch it, since after a
                // long sleep the stream carries nothing until this request is granted or the stream is made again
                if once_more {
                    self.permission_retry = Some(now + MAINTENANCE_RETRY_BASE);
                }
                return;
            }
            self.destroy_after_channel_rebind_exhausted();
            return;
        }
        self.destroy_allocation(operation, status, stun_code);
    }

    fn destroy_allocation(&mut self, operation: Operation, status: i32, stun_code: i32) {
        self.complete(operation, status, stun_code);
        self.controls.clear();
        self.pending.clear();
        self.channel = None;
        self.allocation_refresh = None;
        self.allocation_expires_at = None;
        self.permission_refresh = None;
        self.channel_refresh = None;
        self.permission_retry = None;
        self.channel_retry = None;
        self.keepalive = None;
        self.keepalive_transaction = None;
        self.relay = None;
        if operation == Operation::Deallocate {
            self.set_state(STATE_DEALLOCATED);
        } else {
            self.set_state(STATE_DESTROYING);
        }
    }

    fn destroy_after_channel_rebind_exhausted(&mut self) {
        self.controls.clear();
        self.pending.clear();
        self.channel = None;
        self.permission_refresh = None;
        self.channel_refresh = None;
        self.permission_retry = None;
        self.channel_retry = None;
        self.keepalive = None;
        self.keepalive_transaction = None;
        self.push_event(NativeEvent {
            kind: EVENT_CHANNEL_REBIND_EXHAUSTED,
            status: RESULT_TIMEOUT,
            state: STATE_DESTROYING,
            ..NativeEvent::default()
        });
        self.set_state(STATE_DESTROYING);
    }

    fn schedule_maintenance_retry(&mut self, operation: Operation, now: Instant) -> bool {
        let failures = match operation {
            Operation::Refresh => {
                self.refresh_failures = self.refresh_failures.saturating_add(1);
                self.refresh_failures
            }
            Operation::Permission => {
                self.permission_failures = self.permission_failures.saturating_add(1);
                self.permission_failures
            }
            Operation::Channel => {
                self.channel_failures = self.channel_failures.saturating_add(1);
                self.channel_failures
            }
            Operation::Allocate | Operation::Deallocate => return true,
        };
        if operation == Operation::Channel && failures >= MAX_CHANNEL_MAINTENANCE_FAILURES {
            return false;
        }
        let shift = u32::from(failures.saturating_sub(1).min(5));
        let delay = MAINTENANCE_RETRY_BASE
            .saturating_mul(1u32 << shift)
            .min(MAINTENANCE_RETRY_MAX);
        match operation {
            Operation::Refresh => self.allocation_refresh = Some(now + delay),
            Operation::Permission => self.permission_retry = Some(now + delay),
            Operation::Channel => self.channel_retry = Some(now + delay),
            Operation::Allocate | Operation::Deallocate => {}
        }
        true
    }

    fn complete(&mut self, operation: Operation, status: i32, stun_code: i32) {
        self.push_event(NativeEvent {
            kind: EVENT_REQUEST_COMPLETE,
            method: operation.method(),
            status,
            stun_code,
            state: self.state,
            channel: self.channel.unwrap_or(0),
            address: self
                .relay
                .map(NativeAddress::from_socket_addr)
                .unwrap_or_default(),
            ..NativeEvent::default()
        });
    }

    fn next_deadline(&self) -> Option<Instant> {
        self.pending
            .iter()
            .map(|pending| pending.next_attempt)
            .chain(self.allocation_refresh)
            .chain(self.permission_refresh)
            .chain(self.channel_refresh)
            .chain(self.permission_retry)
            .chain(self.channel_retry)
            .chain(self.keepalive)
            .min()
    }
}

struct MessageBuilder {
    bytes: Vec<u8>,
    transaction: [u8; 12],
}

fn set_message_length(bytes: &mut [u8], trailing: usize) -> Result<()> {
    let length = u16::try_from(bytes.len() - 20 + trailing)
        .context("STUN message too large for u16 length")?;
    bytes[2..4].copy_from_slice(&length.to_be_bytes());
    Ok(())
}

impl MessageBuilder {
    fn with_transaction(kind: u16, transaction: [u8; 12]) -> Self {
        let mut bytes = Vec::with_capacity(256);
        bytes.extend_from_slice(&kind.to_be_bytes());
        bytes.extend_from_slice(&0u16.to_be_bytes());
        bytes.extend_from_slice(&MAGIC_COOKIE.to_be_bytes());
        bytes.extend_from_slice(&transaction);
        Self { bytes, transaction }
    }

    fn attribute(mut self, kind: u16, value: &[u8]) -> Self {
        self.bytes.extend_from_slice(&kind.to_be_bytes());
        self.bytes
            .extend_from_slice(&(value.len() as u16).to_be_bytes());
        self.bytes.extend_from_slice(value);
        while !self.bytes.len().is_multiple_of(4) {
            self.bytes.push(0);
        }
        self
    }

    fn xor_address(self, kind: u16, address: SocketAddr) -> Self {
        let value = encode_xor_address(address, &self.transaction);
        self.attribute(kind, &value)
    }

    fn integrity(mut self, key: &[u8; 16]) -> Result<Self> {
        set_message_length(&mut self.bytes, 24)?;
        let mut mac = <Hmac<Sha1> as hmac::digest::KeyInit>::new_from_slice(key)
            .context("HMAC-SHA1 accepts a 16-byte key")?;
        mac.update(&self.bytes);
        let integrity = mac.finalize().into_bytes();
        Ok(self.attribute(ATTR_MESSAGE_INTEGRITY, &integrity))
    }

    /// A request as libwebrtc sends one: MESSAGE-INTEGRITY last, no FINGERPRINT.
    fn finish_authenticated_request(self, key: &[u8; 16]) -> Result<Vec<u8>> {
        self.integrity(key)?.finish_request()
    }

    fn finish_request(mut self) -> Result<Vec<u8>> {
        set_message_length(&mut self.bytes, 0)?;
        Ok(self.bytes)
    }

    /// The tests' relay answers as VK's do, with a FINGERPRINT.
    #[cfg(test)]
    fn finish_authenticated(self, key: &[u8; 16]) -> Result<Vec<u8>> {
        self.integrity(key)?.finish()
    }

    #[cfg(test)]
    fn finish(mut self) -> Result<Vec<u8>> {
        set_message_length(&mut self.bytes, 8)?;
        let fingerprint = crc32fast::hash(&self.bytes) ^ FINGERPRINT_XOR;
        self = self.attribute(ATTR_FINGERPRINT, &fingerprint.to_be_bytes());
        Ok(self.bytes)
    }
}

fn transaction_id() -> [u8; 12] {
    // 256 is 4 × 64: the low six bits of a random byte pick each of the 64 characters alike
    rand::random::<[u8; 12]>().map(|byte| TRANSACTION_ALPHABET[usize::from(byte & 63)])
}

fn verify_integrity(packet: &[u8], message: &Message<'_>, key: Option<&[u8; 16]>) -> bool {
    let (Some(key), Some(integrity)) = (key, message.attribute(ATTR_MESSAGE_INTEGRITY)) else {
        return false;
    };
    if integrity.value.len() != 20 || integrity.header_start < 20 {
        return false;
    }
    let mut signed = packet[..integrity.header_start].to_vec();
    let Ok(signed_length) = u16::try_from(integrity.header_start + 24 - 20) else {
        return false;
    };
    signed[2..4].copy_from_slice(&signed_length.to_be_bytes());
    let Ok(mut mac) = <Hmac<Sha1> as hmac::digest::KeyInit>::new_from_slice(key) else {
        return false;
    };
    mac.update(&signed);
    mac.verify_slice(integrity.value).is_ok()
}

fn error_code(message: &Message<'_>) -> Option<u16> {
    let value = message.attribute(ATTR_ERROR_CODE)?.value;
    if value.len() < 4 || value[2] > 6 || value[3] > 99 {
        return None;
    }
    Some(u16::from(value[2]) * 100 + u16::from(value[3]))
}

fn response_requires_integrity(message: &Message<'_>) -> bool {
    match message.class() {
        Class::Success => true,
        Class::Error => !matches!(error_code(message), Some(400 | 401 | 420 | 438)),
        _ => false,
    }
}

fn requires_allocation_recreate(operation: Operation, code: u16) -> bool {
    code == 437 || (operation == Operation::Channel && code == 400)
}

fn attribute_u32(message: &Message<'_>, kind: u16) -> Option<u32> {
    let value: [u8; 4] = message.attribute(kind)?.value.try_into().ok()?;
    Some(u32::from_be_bytes(value))
}

/// When libwebrtc refreshes an allocation the relay granted for `lifetime` seconds, counted from the answer
/// (TurnPort::ScheduleRefresh): a minute before it ends (540 s of VK's 600: Chrome's Refresh at +540.3 s), half of it
/// when it is under two minutes, and 59 minutes for one longer than an hour.
fn allocation_refresh_after(lifetime: u32) -> Duration {
    const LONGEST: u32 = 60 * 60;
    let millis = if lifetime < 120 {
        u64::from(lifetime) * 500
    } else if lifetime > LONGEST {
        u64::from(LONGEST - 60) * 1_000
    } else {
        u64::from(lifetime - 60) * 1_000
    };
    Duration::from_millis(millis).max(Duration::from_millis(500))
}

fn encode_xor_address(address: SocketAddr, transaction: &[u8; 12]) -> Vec<u8> {
    let mut value = Vec::with_capacity(if address.is_ipv4() { 8 } else { 20 });
    value.push(0);
    value.push(if address.is_ipv4() { 1 } else { 2 });
    value.extend_from_slice(&(address.port() ^ (MAGIC_COOKIE >> 16) as u16).to_be_bytes());
    match address.ip() {
        IpAddr::V4(ip) => {
            value
                .extend_from_slice(&(u32::from_be_bytes(ip.octets()) ^ MAGIC_COOKIE).to_be_bytes());
        }
        IpAddr::V6(ip) => {
            let mut mask = [0u8; 16];
            mask[..4].copy_from_slice(&MAGIC_COOKIE.to_be_bytes());
            mask[4..].copy_from_slice(transaction);
            for (octet, mask) in ip.octets().into_iter().zip(mask) {
                value.push(octet ^ mask);
            }
        }
    }
    value
}

fn decode_xor_address(value: &[u8], transaction: &[u8; 12]) -> Result<SocketAddr> {
    if value.len() < 4 || value[0] != 0 {
        bail!("TURN XOR address is malformed");
    }
    let port = u16::from_be_bytes([value[2], value[3]]) ^ (MAGIC_COOKIE >> 16) as u16;
    let ip = match (value[1], value.len()) {
        (1, 8) => {
            let encoded = u32::from_be_bytes(value[4..8].try_into()?);
            IpAddr::V4(Ipv4Addr::from(encoded ^ MAGIC_COOKIE))
        }
        (2, 20) => {
            let mut mask = [0u8; 16];
            mask[..4].copy_from_slice(&MAGIC_COOKIE.to_be_bytes());
            mask[4..].copy_from_slice(transaction);
            let mut octets = [0u8; 16];
            for index in 0..16 {
                octets[index] = value[index + 4] ^ mask[index];
            }
            IpAddr::V6(Ipv6Addr::from(octets))
        }
        _ => bail!("TURN XOR address family is invalid"),
    };
    Ok(SocketAddr::new(ip, port))
}

/// Card p3-ping-light (P3 plan PL-4): a ping's one allocation reaches many servers, so it does not use [`NativeCore`] (one
/// peer an allocation, its timers and its channel); its few requests are built here, in a stream's own form (libwebrtc's,
/// card 1: the method's attributes, then USERNAME REALM NONCE and MESSAGE-INTEGRITY, no FINGERPRINT).
pub(crate) mod ping_wire {
    use super::*;

    /// A login's long-term credentials once its relay named the realm and the nonce (RFC 8489 §9.2: MD5 of
    /// `username:realm:password`).
    #[derive(Clone)]
    pub(crate) struct Auth {
        username: Arc<str>,
        password: Arc<str>,
        realm: Vec<u8>,
        nonce: Vec<u8>,
        key: [u8; 16],
    }

    impl Auth {
        pub(crate) fn new(username: &str, password: &str, realm: &[u8], nonce: &[u8]) -> Self {
            let mut digest = Md5::new();
            digest.update(username.as_bytes());
            digest.update(b":");
            digest.update(realm);
            digest.update(b":");
            digest.update(password.as_bytes());
            Self {
                username: Arc::from(username),
                password: Arc::from(password),
                realm: realm.to_vec(),
                nonce: nonce.to_vec(),
                key: digest.finalize().into(),
            }
        }

        /// The same login under a new nonce (a 438 Stale Nonce).
        pub(crate) fn renewed(&self, realm: &[u8], nonce: &[u8]) -> Self {
            Self::new(&self.username, &self.password, realm, nonce)
        }

        fn sign(&self, builder: MessageBuilder) -> Result<Vec<u8>> {
            builder
                .attribute(ATTR_USERNAME, self.username.as_bytes())
                .attribute(ATTR_REALM, &self.realm)
                .attribute(ATTR_NONCE, &self.nonce)
                .finish_authenticated_request(&self.key)
        }
    }

    pub(crate) fn transaction() -> [u8; 12] {
        transaction_id()
    }

    /// An Allocate: unsigned the first time (the relay answers 401 with its realm and nonce), signed after.
    pub(crate) fn allocate(transaction: [u8; 12], ipv6: bool, auth: Option<&Auth>) -> Result<Vec<u8>> {
        let mut builder = MessageBuilder::with_transaction(METHOD_ALLOCATE as u16, transaction)
            .attribute(ATTR_REQUESTED_TRANSPORT, &[17, 0, 0, 0]);
        if ipv6 {
            builder = builder.attribute(ATTR_REQUESTED_ADDRESS_FAMILY, &[2, 0, 0, 0]);
        }
        match auth {
            Some(auth) => auth.sign(builder),
            None => builder.finish_request(),
        }
    }

    pub(crate) fn permission(transaction: [u8; 12], peer: SocketAddr, auth: &Auth) -> Result<Vec<u8>> {
        auth.sign(MessageBuilder::with_transaction(METHOD_CREATE_PERMISSION as u16, transaction).xor_address(ATTR_XOR_PEER_ADDRESS, peer))
    }

    /// The release: a Refresh with LIFETIME 0, as a stream's at its end.
    pub(crate) fn release(transaction: [u8; 12], auth: &Auth) -> Result<Vec<u8>> {
        auth.sign(MessageBuilder::with_transaction(METHOD_REFRESH as u16, transaction).attribute(ATTR_LIFETIME, &0u32.to_be_bytes()))
    }

    /// What a relay's answer to one of these requests says.
    #[derive(Debug, PartialEq, Eq)]
    pub(crate) enum Reply {
        /// a success; an Allocate's carries the relayed address
        Done(Option<SocketAddr>),
        /// 401 or 438: sign again with this realm and nonce
        Challenge(Vec<u8>, Vec<u8>),
        Refused(u16),
    }

    /// The answer `packet` is, if it is one: its transaction, its method and what it says. A success to a signed request
    /// counts only with its MESSAGE-INTEGRITY good under `auth` (as [`NativeCore`] reads one).
    pub(crate) fn reply(packet: &[u8], auth: Option<&Auth>) -> Option<([u8; 12], u32, Reply)> {
        let message = Message::decode(packet).ok()?;
        let method = u32::from(message.method());
        let transaction = message.transaction();
        let reply = match message.class() {
            Class::Success => {
                if auth.is_some() && !verify_integrity(packet, &message, auth.map(|auth| &auth.key)) {
                    return None;
                }
                let relayed = message
                    .attribute(ATTR_XOR_RELAYED_ADDRESS)
                    .and_then(|attribute| decode_xor_address(attribute.value, &transaction).ok());
                Reply::Done(relayed)
            }
            Class::Error => {
                let code = error_code(&message)?;
                match (code, message.attribute(ATTR_REALM), message.attribute(ATTR_NONCE)) {
                    (401 | 438, Some(realm), Some(nonce)) => Reply::Challenge(realm.value.to_vec(), nonce.value.to_vec()),
                    _ => Reply::Refused(code),
                }
            }
            _ => return None,
        };
        Some((transaction, method, reply))
    }

    /// A relay's answers, as VK's sign them, for the tests' relays (ping_tests.rs).
    #[cfg(test)]
    pub(crate) mod relay {
        use super::*;

        /// The request's method and transaction, and whether it is signed; None for anything but a request.
        pub(crate) fn request_of(packet: &[u8]) -> Option<(u32, [u8; 12], bool)> {
            let message = Message::decode(packet).ok()?;
            (message.class() == Class::Request)
                .then(|| (u32::from(message.method()), message.transaction(), message.attribute(ATTR_MESSAGE_INTEGRITY).is_some()))
        }

        pub(crate) fn peer_of(packet: &[u8]) -> Option<SocketAddr> {
            let message = Message::decode(packet).ok()?;
            decode_xor_address(message.attribute(ATTR_XOR_PEER_ADDRESS)?.value, &message.transaction()).ok()
        }

        pub(crate) fn challenge(method: u32, transaction: [u8; 12], realm: &[u8], nonce: &[u8]) -> Vec<u8> {
            MessageBuilder::with_transaction(method as u16 | 0x0110, transaction)
                .attribute(ATTR_ERROR_CODE, &[0, 0, 4, 1])
                .attribute(ATTR_REALM, realm)
                .attribute(ATTR_NONCE, nonce)
                .finish()
                .unwrap()
        }

        pub(crate) fn refused(method: u32, transaction: [u8; 12], code: u16) -> Vec<u8> {
            MessageBuilder::with_transaction(method as u16 | 0x0110, transaction)
                .attribute(ATTR_ERROR_CODE, &[0, 0, (code / 100) as u8, (code % 100) as u8])
                .finish()
                .unwrap()
        }

        pub(crate) fn success(method: u32, transaction: [u8; 12], relayed: Option<SocketAddr>, auth: &Auth) -> Vec<u8> {
            let mut builder = MessageBuilder::with_transaction(method as u16 | 0x0100, transaction);
            if let Some(relayed) = relayed {
                builder = builder.xor_address(ATTR_XOR_RELAYED_ADDRESS, relayed);
            }
            builder.finish_authenticated(&auth.key).unwrap()
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        fn kinds_of(wire: &[u8], method: u32) -> Vec<u16> {
            let message = Message::decode(wire).unwrap();
            assert_eq!((message.class(), u32::from(message.method())), (Class::Request, method));
            message.attributes().map(|attribute| attribute.kind).collect()
        }

        fn relay_answer(request: &[u8], class_bits: u16, attributes: &[(u16, Vec<u8>)], key: Option<&[u8; 16]>) -> Vec<u8> {
            let request = Message::decode(request).unwrap();
            let kind = request.method() | class_bits;
            let mut builder = MessageBuilder::with_transaction(kind, request.transaction());
            for (kind, value) in attributes {
                builder = builder.attribute(*kind, value);
            }
            match key {
                Some(key) => builder.finish_authenticated(key).unwrap(),
                None => builder.finish().unwrap(),
            }
        }

        #[test]
        fn an_allocation_is_challenged_signed_answered_and_released_in_a_streams_form() {
            let first = allocate(transaction(), false, None).unwrap();
            assert_eq!(kinds_of(&first, METHOD_ALLOCATE), vec![ATTR_REQUESTED_TRANSPORT]);
            let challenge = relay_answer(&first, 0x0110, &[(ATTR_ERROR_CODE, vec![0, 0, 4, 1]), (ATTR_REALM, b"okcdn.ru".to_vec()), (ATTR_NONCE, b"n1".to_vec())], None);
            let (_, method, said) = reply(&challenge, None).unwrap();
            assert_eq!((method, &said), (METHOD_ALLOCATE, &Reply::Challenge(b"okcdn.ru".to_vec(), b"n1".to_vec())));
            let auth = Auth::new("1700000000:guest", "secret", b"okcdn.ru", b"n1");
            let signed = allocate(transaction(), false, Some(&auth)).unwrap();
            assert_eq!(
                kinds_of(&signed, METHOD_ALLOCATE),
                vec![ATTR_REQUESTED_TRANSPORT, ATTR_USERNAME, ATTR_REALM, ATTR_NONCE, ATTR_MESSAGE_INTEGRITY]
            );
            let relayed = SocketAddr::from(([198, 51, 100, 7], 50_000));
            let transaction_of = Message::decode(&signed).unwrap().transaction();
            let done = relay_answer(&signed, 0x0100, &[(ATTR_XOR_RELAYED_ADDRESS, encode_xor_address(relayed, &transaction_of))], Some(&auth.key));
            assert_eq!(reply(&done, Some(&auth)).unwrap().2, Reply::Done(Some(relayed)));
            // a success not signed with the login's key is no answer
            let forged = relay_answer(&signed, 0x0100, &[], Some(&[7u8; 16]));
            assert!(reply(&forged, Some(&auth)).is_none());
            let peer = SocketAddr::from(([203, 0, 113, 9], 46_400));
            let permission = permission(transaction(), peer, &auth).unwrap();
            assert_eq!(kinds_of(&permission, METHOD_CREATE_PERMISSION)[0], ATTR_XOR_PEER_ADDRESS);
            let release = release(transaction(), &auth).unwrap();
            let message = Message::decode(&release).unwrap();
            assert_eq!(u32::from(message.method()), METHOD_REFRESH);
            assert_eq!(message.attribute(ATTR_LIFETIME).unwrap().value, &[0, 0, 0, 0]);
            let refused = relay_answer(&permission, 0x0110, &[(ATTR_ERROR_CODE, vec![0, 0, 4, 3])], None);
            assert_eq!(reply(&refused, Some(&auth)).unwrap().2, Reply::Refused(403));
        }
    }
}

pub(crate) fn native_status_text(status: i32) -> String {
    let text = match status {
        0 => "success",
        RESULT_BUFFER_TOO_SMALL => "buffer too small",
        RESULT_INVALID_ARGUMENT => "invalid argument",
        RESULT_CLOSED => "closed",
        RESULT_NOT_CONTROL => "not a TURN control response",
        RESULT_TIMEOUT => "request timeout",
        RESULT_AUTHENTICATION => "response authentication failed",
        RESULT_PROTOCOL => "TURN protocol error",
        _ => return format!("TURN status {status}"),
    };
    format!("{text} ({status})")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ready_core() -> (Arc<NativeCore>, [u8; 16]) {
        ready_core_with_lifetime(600)
    }

    fn ready_core_with_lifetime(lifetime: u32) -> (Arc<NativeCore>, [u8; 16]) {
        let core = NativeCore::create_with_profile(
            "127.0.0.1:3478".parse().unwrap(),
            "user",
            "pass",
            "127.0.0.1:9000".parse().unwrap(),
            CsqttTurnProfile::LIBWEBRTC,
        )
        .unwrap();
        core.start_allocation().unwrap();
        let mut wire = [0u8; 2048];
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let initial = Message::decode(&wire[..length]).unwrap();
        let challenge = MessageBuilder::with_transaction(0x0113, initial.transaction())
            .attribute(ATTR_ERROR_CODE, &[0, 0, 4, 1])
            .attribute(ATTR_REALM, b"realm")
            .attribute(ATTR_NONCE, b"nonce")
            .finish()
            .unwrap();
        assert_eq!(core.input_stun(&challenge), 0);
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let authenticated = Message::decode(&wire[..length]).unwrap();
        let key = core.lock().key.unwrap();
        let success = MessageBuilder::with_transaction(0x0103, authenticated.transaction())
            .xor_address(ATTR_XOR_RELAYED_ADDRESS, "127.0.0.1:50000".parse().unwrap())
            .attribute(ATTR_LIFETIME, &lifetime.to_be_bytes())
            .finish_authenticated(&key)
            .unwrap();
        assert_eq!(core.input_stun(&success), 0);
        assert_eq!(core.lock().state, STATE_READY);
        (core, key)
    }

    fn complete_empty_success(core: &NativeCore, method: u16, key: &[u8; 16]) {
        let mut wire = [0u8; 2048];
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let request = Message::decode(&wire[..length]).unwrap();
        assert_eq!(request.method(), method);
        let success = MessageBuilder::with_transaction(0x0100 | method, request.transaction())
            .finish_authenticated(key)
            .unwrap();
        assert_eq!(core.input_stun(&success), 0);
    }

    fn bind_ready_channel(core: &NativeCore, key: &[u8; 16]) {
        core.start_permission().unwrap();
        core.start_channel().unwrap();
        complete_empty_success(core, METHOD_CREATE_PERMISSION as u16, key);
        complete_empty_success(core, METHOD_CHANNEL_BIND as u16, key);
        assert_eq!(core.lock().channel, Some(CHANNEL_NUMBER));
    }

    /// The next control datagram the core would send.
    fn pull_one(core: &NativeCore) -> Vec<u8> {
        let mut wire = [0u8; 2048];
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        wire[..length].to_vec()
    }

    /// A request's attribute types in their order on the wire, after checking it is a well-formed request of `method`
    /// with a transaction id of the base64 alphabet.
    fn attributes_of(wire: &[u8], method: u32) -> Vec<u16> {
        let message = Message::decode(wire).unwrap();
        assert_eq!(message.class(), Class::Request);
        assert_eq!(u32::from(message.method()), method);
        assert_base64_transaction(&message.transaction());
        message.attributes().map(|attribute| attribute.kind).collect()
    }

    fn assert_base64_transaction(transaction: &[u8; 12]) {
        assert!(
            transaction.iter().all(|byte| TRANSACTION_ALPHABET.contains(byte)),
            "transaction id {transaction:02x?} is not 12 characters of the base64 alphabet"
        );
    }

    /// An authenticated request ends on its MESSAGE-INTEGRITY, computed as RFC 8489 says with no FINGERPRINT after it.
    fn assert_signed(wire: &[u8], key: &[u8; 16]) {
        let message = Message::decode(wire).unwrap();
        let integrity = message.attribute(ATTR_MESSAGE_INTEGRITY).unwrap();
        assert_eq!(integrity.header_start + 24, wire.len(), "MESSAGE-INTEGRITY is not the last attribute");
        assert!(verify_integrity(wire, &message, Some(key)));
    }

    const AUTH: [u16; 4] = [ATTR_USERNAME, ATTR_REALM, ATTR_NONCE, ATTR_MESSAGE_INTEGRITY];

    fn with_auth(own: &[u16]) -> Vec<u16> {
        own.iter().chain(AUTH.iter()).copied().collect()
    }

    /// The Allocate as Chrome 155 and VK's app send it: REQUESTED-TRANSPORT (UDP) alone, then with the relay's realm and
    /// nonce — no FINGERPRINT, LIFETIME, REQUESTED-ADDRESS-FAMILY or 0x8021.
    #[test]
    fn allocate_carries_requested_transport_alone() {
        let core = NativeCore::create(
            "127.0.0.1:3478".parse().unwrap(),
            "user",
            "pass",
            "127.0.0.1:9000".parse().unwrap(),
        )
        .unwrap();
        core.start_allocation().unwrap();
        let first = pull_one(&core);
        assert_eq!(attributes_of(&first, METHOD_ALLOCATE), [ATTR_REQUESTED_TRANSPORT]);
        assert_eq!(first.len(), 28);
        assert_eq!(&first[20..], [0x00, 0x19, 0x00, 0x04, 17, 0, 0, 0]);
        let challenge = MessageBuilder::with_transaction(0x0113, Message::decode(&first).unwrap().transaction())
            .attribute(ATTR_ERROR_CODE, &[0, 0, 4, 1])
            .attribute(ATTR_REALM, b"realm")
            .attribute(ATTR_NONCE, b"nonce")
            .finish()
            .unwrap();
        assert_eq!(core.input_stun(&challenge), 0);
        let retry = pull_one(&core);
        assert_eq!(attributes_of(&retry, METHOD_ALLOCATE), with_auth(&[ATTR_REQUESTED_TRANSPORT]));
        assert_signed(&retry, &core.lock().key.unwrap());
    }

    /// An IPv6 server is asked for in words: a relay gives IPv4 unless asked (RFC 6156 §4.2).
    #[test]
    fn allocate_for_an_ipv6_server_names_its_family() {
        let core = NativeCore::create(
            "127.0.0.1:3478".parse().unwrap(),
            "user",
            "pass",
            "[2001:db8::1]:9000".parse().unwrap(),
        )
        .unwrap();
        core.start_allocation().unwrap();
        let first = pull_one(&core);
        assert_eq!(
            attributes_of(&first, METHOD_ALLOCATE),
            [ATTR_REQUESTED_TRANSPORT, ATTR_REQUESTED_ADDRESS_FAMILY]
        );
        assert_eq!(
            Message::decode(&first).unwrap().attribute(ATTR_REQUESTED_ADDRESS_FAMILY).unwrap().value,
            [2, 0, 0, 0]
        );
    }

    #[test]
    fn refresh_carries_no_lifetime() {
        let (core, key) = ready_core();
        core.lock().start_operation(Operation::Refresh, true, 0).unwrap();
        let refresh = pull_one(&core);
        assert_eq!(attributes_of(&refresh, METHOD_REFRESH), AUTH);
        assert_signed(&refresh, &key);
    }

    /// A stream that stops releases its allocation as Chrome's call does when it hangs up: Refresh with LIFETIME 0.
    #[test]
    fn a_stopped_stream_releases_its_allocation() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        core.graceful_shutdown().unwrap();
        let release = pull_one(&core);
        assert_eq!(attributes_of(&release, METHOD_REFRESH), with_auth(&[ATTR_LIFETIME]));
        assert_eq!(Message::decode(&release).unwrap().attribute(ATTR_LIFETIME).unwrap().value, [0, 0, 0, 0]);
        assert_signed(&release, &key);
        assert!(core.pull_control(&mut [0u8; 2048]).unwrap().is_none(), "something more than the release went");
    }

    #[test]
    fn create_permission_carries_the_peer_and_the_credentials() {
        let (core, key) = ready_core();
        core.start_permission().unwrap();
        let permission = pull_one(&core);
        assert_eq!(attributes_of(&permission, METHOD_CREATE_PERMISSION), with_auth(&[ATTR_XOR_PEER_ADDRESS]));
        assert_signed(&permission, &key);
    }

    #[test]
    fn channel_bind_carries_its_number_the_peer_and_the_credentials() {
        let (core, key) = ready_core();
        core.start_channel().unwrap();
        let bind = pull_one(&core);
        assert_eq!(
            attributes_of(&bind, METHOD_CHANNEL_BIND),
            with_auth(&[ATTR_CHANNEL_NUMBER, ATTR_XOR_PEER_ADDRESS])
        );
        assert_signed(&bind, &key);
    }

    /// The keepalive in VK's Android app's form, the stream's first datagram: a Binding of 28 bytes, 0x8021 alone.
    #[test]
    fn the_keepalive_is_the_apps_binding() {
        let core = NativeCore::create(
            "127.0.0.1:3478".parse().unwrap(),
            "user",
            "pass",
            "127.0.0.1:9000".parse().unwrap(),
        )
        .unwrap();
        core.start_keepalive().unwrap();
        let binding = pull_one(&core);
        assert_eq!(attributes_of(&binding, METHOD_BINDING), [ATTR_VK_STUN_CUSTOM]);
        assert_eq!(binding.len(), 28);
        assert_eq!(&binding[..8], [0x00, 0x01, 0x00, 0x08, 0x21, 0x12, 0xa4, 0x42]);
        assert_eq!(&binding[20..], [0x80, 0x21, 0x00, 0x04, 0xfc, 0x09, 0xb4, 0x6f]);
        // over TCP and TLS no keepalive goes (the TCP connection has its own)
        let stream = NativeCore::create_with_transport(
            "127.0.0.1:3478".parse().unwrap(),
            "user",
            "pass",
            "127.0.0.1:9000".parse().unwrap(),
            TurnControlTransport::Stream,
        )
        .unwrap();
        stream.start_keepalive().unwrap();
        assert!(stream.pull_control(&mut [0u8; 2048]).unwrap().is_none());
    }

    /// libwebrtc's transaction ids: 12 characters of the base64 alphabet, every one of the 64 in use.
    #[test]
    fn transaction_ids_are_base64_characters() {
        let mut seen = [false; 256];
        for _ in 0..4_000 {
            let transaction = transaction_id();
            assert_base64_transaction(&transaction);
            for byte in transaction {
                seen[usize::from(byte)] = true;
            }
        }
        assert_eq!(seen.iter().filter(|seen| **seen).count(), 64);
        assert!(TRANSACTION_ALPHABET.iter().all(|byte| seen[usize::from(*byte)]));
    }

    #[test]
    fn native_layout_remains_stable() {
        assert_eq!(std::mem::size_of::<NativeAddress>(), 20);
        assert_eq!(std::mem::align_of::<NativeAddress>(), 2);
        assert_eq!(std::mem::size_of::<NativeEvent>(), 52);
        assert_eq!(std::mem::align_of::<NativeEvent>(), 4);
    }

    #[test]
    fn stale_nonce_retries_with_the_same_realm_and_new_transaction() {
        let core = NativeCore::create(
            "127.0.0.1:3478".parse().unwrap(),
            "user",
            "pass",
            "127.0.0.1:9000".parse().unwrap(),
        )
        .unwrap();
        core.start_allocation().unwrap();
        let mut wire = [0u8; 2048];
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let initial = Message::decode(&wire[..length]).unwrap();
        let challenge = MessageBuilder::with_transaction(0x0113, initial.transaction())
            .attribute(ATTR_ERROR_CODE, &[0, 0, 4, 1])
            .attribute(ATTR_REALM, b"realm")
            .attribute(ATTR_NONCE, b"nonce-1")
            .finish()
            .unwrap();
        assert_eq!(core.input_stun(&challenge), 0);
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let authenticated = Message::decode(&wire[..length]).unwrap();
        assert_eq!(
            authenticated.attribute(ATTR_NONCE).unwrap().value,
            b"nonce-1"
        );
        while core.pull_event().unwrap().is_some() {}
        let first_authenticated_transaction = authenticated.transaction();
        let key = {
            let inner = core.lock();
            inner.key.unwrap()
        };
        let stale = MessageBuilder::with_transaction(0x0113, first_authenticated_transaction)
            .attribute(ATTR_ERROR_CODE, &[0, 0, 4, 38])
            .attribute(ATTR_NONCE, b"nonce-2")
            .finish()
            .unwrap();
        assert_eq!(core.input_stun(&stale), 0);
        assert!(core.pull_event().unwrap().is_none());
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let retried = Message::decode(&wire[..length]).unwrap();
        assert_ne!(retried.transaction(), first_authenticated_transaction);
        assert_eq!(retried.attribute(ATTR_REALM).unwrap().value, b"realm");
        assert_eq!(retried.attribute(ATTR_NONCE).unwrap().value, b"nonce-2");
        assert!(verify_integrity(&wire[..length], &retried, Some(&key)));
    }

    #[test]
    fn unauthenticated_allocation_mismatch_is_ignored() {
        let (core, _) = ready_core();
        core.lock()
            .start_operation(Operation::Refresh, true, 0)
            .unwrap();
        let mut wire = [0u8; 2048];
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let refresh = Message::decode(&wire[..length]).unwrap();
        let mismatch = MessageBuilder::with_transaction(0x0114, refresh.transaction())
            .attribute(ATTR_ERROR_CODE, &[0, 0, 4, 37])
            .finish()
            .unwrap();
        assert_eq!(core.input_stun(&mismatch), RESULT_AUTHENTICATION);
        assert_eq!(core.lock().state, STATE_READY);
    }

    #[test]
    fn authenticated_allocation_mismatch_destroys_allocation() {
        let (core, key) = ready_core();
        core.lock()
            .start_operation(Operation::Refresh, true, 0)
            .unwrap();
        let mut wire = [0u8; 2048];
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let refresh = Message::decode(&wire[..length]).unwrap();
        let mismatch = MessageBuilder::with_transaction(0x0114, refresh.transaction())
            .attribute(ATTR_ERROR_CODE, &[0, 0, 4, 37])
            .finish_authenticated(&key)
            .unwrap();
        assert_eq!(core.input_stun(&mismatch), 0);
        assert_eq!(core.lock().state, STATE_DESTROYING);
    }

    #[test]
    fn channel_bind_bad_request_destroys_allocation() {
        let (core, key) = ready_core();
        core.start_channel().unwrap();
        let mut wire = [0u8; 2048];
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let bind = Message::decode(&wire[..length]).unwrap();
        let bad_request = MessageBuilder::with_transaction(0x0119, bind.transaction())
            .attribute(ATTR_ERROR_CODE, &[0, 0, 4, 0])
            .finish_authenticated(&key)
            .unwrap();
        assert_eq!(core.input_stun(&bad_request), 0);
        assert_eq!(core.lock().state, STATE_DESTROYING);
    }

    #[test]
    fn retransmission_schedule_matches_the_previous_pjnath_configuration() {
        let core = NativeCore::create(
            "127.0.0.1:3478".parse().unwrap(),
            "user",
            "pass",
            "127.0.0.1:9000".parse().unwrap(),
        )
        .unwrap();
        core.start_allocation().unwrap();
        let mut wire = [0u8; 2048];
        core.pull_control(&mut wire).unwrap().unwrap();
        let mut inner = core.lock();
        for expected in [400, 800, 1600, 1600, 1600, 1600] {
            let deadline = inner.pending[0].next_attempt;
            inner.expire_transactions(deadline);
            assert_eq!(
                inner.pending[0].next_attempt - deadline,
                Duration::from_millis(expected)
            );
            assert_eq!(inner.controls.len(), 1);
            inner.controls.clear();
        }
        let timeout = inner.pending[0].next_attempt;
        inner.expire_transactions(timeout);
        assert!(inner.pending.is_empty());
        assert!(inner.events.iter().any(|event| {
            event.kind == EVENT_REQUEST_COMPLETE
                && event.method == METHOD_ALLOCATE
                && event.status == RESULT_TIMEOUT
        }));
    }

    #[test]
    fn stream_transport_sends_a_control_request_once() {
        let core = NativeCore::create_with_transport(
            "127.0.0.1:3478".parse().unwrap(),
            "user",
            "pass",
            "127.0.0.1:9000".parse().unwrap(),
            TurnControlTransport::Stream,
        )
        .unwrap();
        core.start_allocation().unwrap();
        let mut wire = [0u8; 2048];
        core.pull_control(&mut wire).unwrap().unwrap();
        let mut inner = core.lock();
        let deadline = inner.pending[0].next_attempt;
        inner.expire_transactions(deadline);
        assert!(inner.pending.is_empty());
        assert!(inner.controls.is_empty());
        assert!(inner.events.iter().any(|event| {
            event.kind == EVENT_REQUEST_COMPLETE
                && event.method == METHOD_ALLOCATE
                && event.status == RESULT_TIMEOUT
        }));
    }

    /// The TURN requests waiting to go (the keepalive Bindings left out): (method, transaction) of each.
    fn turn_requests(core: &NativeCore) -> Vec<(u16, [u8; 12])> {
        pull_requests(core).into_iter().filter(|request| u32::from(request.0) != METHOD_BINDING).collect()
    }

    /// The methods of the TURN requests one look at the deadlines sends.
    fn turn_requests_of_a_poll(core: &NativeCore) -> Vec<u16> {
        core.poll().unwrap();
        turn_requests(core).into_iter().map(|request| request.0).collect()
    }

    /// Sleeps (on the boot clock) until `margin` before `deadline` (a negative margin: after it).
    fn sleep_until(deadline: Instant, early: Duration) {
        crate::clock::tests::sleep(deadline.saturating_duration_since(Instant::now()).saturating_sub(early));
    }

    /// libwebrtc's three timers (Chrome 155 on the wire: CreatePermission every 240.0 s, ChannelBind every 240.08 s,
    /// Refresh at +540.3 s): the permission 240 s after it was asked, the channel 240 s after the relay's answer (a round
    /// trip of 80 ms makes the 240.08), the allocation a minute before the lifetime the relay granted.
    #[test]
    fn permission_channel_and_allocation_each_on_a_timer_of_its_own() {
        let (core, key) = ready_core_with_lifetime(600);
        {
            let inner = core.lock();
            assert_eq!(
                inner.allocation_expires_at.unwrap() - inner.allocation_refresh.unwrap(),
                Duration::from_secs(60),
                "the allocation is not refreshed a minute before its 600 s"
            );
        }
        core.start_permission().unwrap();
        let permission_sent = core.lock().pending[0].sent;
        let permission = Message::decode(&pull_one(&core)).unwrap().transaction();
        crate::clock::tests::sleep(Duration::from_millis(80));
        answer(&core, &key, METHOD_CREATE_PERMISSION, permission, None);
        assert_eq!(core.lock().permission_refresh, Some(permission_sent + Duration::from_secs(240)));

        core.start_channel().unwrap();
        let channel_sent = core.lock().pending[0].sent;
        let channel = Message::decode(&pull_one(&core)).unwrap().transaction();
        crate::clock::tests::sleep(Duration::from_millis(80));
        let before = Instant::now();
        answer(&core, &key, METHOD_CHANNEL_BIND, channel, None);
        let after = Instant::now();
        let channel_due = core.lock().channel_refresh.unwrap();
        assert!(channel_due >= before + Duration::from_secs(240) && channel_due <= after + Duration::from_secs(240));
        assert!(channel_due - channel_sent >= Duration::from_millis(240_080), "the channel is not counted from the answer");
        assert!(channel_due > permission_sent + Duration::from_secs(240), "the two timers are one");

        // each goes alone when its own time comes, nothing before it
        let permission_due = core.lock().permission_refresh.unwrap();
        sleep_until(permission_due, Duration::from_millis(50));
        assert!(turn_requests_of_a_poll(&core).is_empty(), "a request went before its 240 s");
        sleep_until(permission_due, Duration::ZERO);
        core.poll().unwrap();
        let asked = turn_requests(&core);
        assert_eq!(asked.iter().map(|request| request.0).collect::<Vec<_>>(), [METHOD_CREATE_PERMISSION as u16]);
        answer(&core, &key, METHOD_CREATE_PERMISSION, asked[0].1, None);
        sleep_until(channel_due, Duration::ZERO);
        assert_eq!(turn_requests_of_a_poll(&core), [METHOD_CHANNEL_BIND as u16]);
    }

    /// The Refresh goes alone at 540 s of the relay's 600, and its answer's lifetime sets the next one.
    #[test]
    fn the_allocation_is_refreshed_a_minute_before_its_lifetime() {
        let (core, key) = ready_core_with_lifetime(600);
        let due = core.lock().allocation_refresh.unwrap();
        sleep_until(due, Duration::from_millis(50));
        assert!(turn_requests_of_a_poll(&core).is_empty());
        sleep_until(due, Duration::ZERO);
        core.poll().unwrap();
        let refresh = pull_requests(&core).into_iter().find(|request| u32::from(request.0) == METHOD_REFRESH).unwrap();
        let before = Instant::now();
        let success = MessageBuilder::with_transaction(0x0104, refresh.1)
            .attribute(ATTR_LIFETIME, &7_200u32.to_be_bytes())
            .finish_authenticated(&key)
            .unwrap();
        assert_eq!(core.input_stun(&success), 0);
        let next = core.lock().allocation_refresh.unwrap();
        assert!(next >= before + Duration::from_secs(3_540) && next <= Instant::now() + Duration::from_secs(3_540));
    }

    /// The keepalive Binding: every 10 s, the next one 10 s after the server's answer (Chrome every 10.08 s, VK's app
    /// every 10.1 s), whatever else the same look sends; an answer to another Binding moves nothing.
    #[test]
    fn the_keepalive_goes_every_ten_seconds_from_its_answer() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        let due = core.lock().keepalive.unwrap();
        // the allocation's refresh falls due in the same look: both go
        core.lock().allocation_refresh = Some(due);
        sleep_until(due, Duration::ZERO);
        let before = Instant::now();
        core.poll().unwrap();
        let after = Instant::now();
        let sent: Vec<_> = pull_requests(&core);
        assert_eq!(sent.iter().map(|request| u32::from(request.0)).collect::<Vec<_>>(), [METHOD_REFRESH, METHOD_BINDING]);
        let unanswered = core.lock().keepalive.unwrap();
        assert!(unanswered >= before + KEEPALIVE_INTERVAL && unanswered <= after + KEEPALIVE_INTERVAL);
        crate::clock::tests::sleep(Duration::from_millis(80));
        let stranger = MessageBuilder::with_transaction(0x0101, transaction_id())
            .xor_address(0x0020, "203.0.113.7:40000".parse().unwrap())
            .finish()
            .unwrap();
        assert_eq!(core.input_stun(&stranger), RESULT_NOT_CONTROL);
        assert_eq!(core.lock().keepalive, Some(unanswered));
        let answer = MessageBuilder::with_transaction(0x0101, sent[1].1)
            .xor_address(0x0020, "203.0.113.7:40000".parse().unwrap())
            .finish()
            .unwrap();
        let before = Instant::now();
        assert_eq!(core.input_stun(&answer), 0);
        let answered = core.lock().keepalive.unwrap();
        assert!(answered >= before + KEEPALIVE_INTERVAL && answered <= Instant::now() + KEEPALIVE_INTERVAL);
        assert!(answered - unanswered >= Duration::from_millis(80));
    }

    #[test]
    fn a_channel_bind_moves_only_the_channels_timer() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        let permission_due = Instant::now() + Duration::from_secs(3);
        core.lock().permission_refresh = Some(permission_due);
        let channel_before = core.lock().channel_refresh;
        crate::clock::tests::sleep(Duration::from_millis(5));
        core.start_channel().unwrap();
        complete_empty_success(&core, METHOD_CHANNEL_BIND as u16, &key);
        assert_eq!(core.lock().permission_refresh, Some(permission_due));
        assert_ne!(core.lock().channel_refresh, channel_before);
    }

    /// A refresh that falls due while a request of its kind is still out is taken off its timer (the request's answer
    /// arms the next one): a deadline left in the past would bring the driver back every millisecond.
    #[test]
    fn a_due_refresh_with_its_request_out_does_not_spin() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        core.start_permission().unwrap();
        core.start_channel().unwrap();
        pull_requests(&core);
        {
            let now = Instant::now();
            let mut inner = core.lock();
            inner.permission_refresh = Some(now);
            inner.channel_refresh = Some(now);
        }
        let wait = core.poll().unwrap().unwrap();
        assert!(turn_requests(&core).is_empty(), "a second request of a kind went while one was out");
        assert!(wait >= Duration::from_millis(100), "the next look is in {wait:?}: a past deadline was left behind");
        let inner = core.lock();
        assert!(inner.permission_refresh.is_none() && inner.channel_refresh.is_none());
    }

    #[test]
    fn a_permission_that_times_out_is_retried_and_leaves_the_channels_timer() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        let channel_due = Instant::now() + Duration::from_secs(240);
        core.lock().channel_refresh = Some(channel_due);
        core.lock().permission_refresh = None;
        core.start_permission().unwrap();
        let mut wire = [0u8; 2048];
        core.pull_control(&mut wire).unwrap().unwrap();
        let mut inner = core.lock();
        for _ in 0..MAX_TRANSMISSIONS {
            let Some(deadline) = inner.pending.first().map(|pending| pending.next_attempt) else {
                break;
            };
            inner.expire_transactions(deadline);
            inner.controls.clear();
        }
        assert_eq!(inner.channel_refresh, Some(channel_due));
        assert!(inner.permission_retry.is_some());
        assert!(inner.permission_refresh.is_none());
    }

    #[test]
    fn long_scheduler_pause_retransmits_once_and_rebases_the_deadline() {
        let (core, key) = ready_core();
        core.start_channel().unwrap();
        let mut wire = [0u8; 2048];
        core.pull_control(&mut wire).unwrap().unwrap();
        let mut inner = core.lock();
        let wake = Instant::now() + Duration::from_secs(11 * 60 * 60);
        inner.expire_transactions(wake);
        assert_eq!(inner.pending[0].transmissions, 2);
        assert_eq!(
            inner.pending[0].next_attempt - wake,
            Duration::from_millis(400)
        );
        assert_eq!(inner.controls.len(), 1);
        drop(inner);
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let request = Message::decode(&wire[..length]).unwrap();
        let response = MessageBuilder::with_transaction(0x0109, request.transaction())
            .finish_authenticated(&key)
            .unwrap();
        assert_eq!(core.input_stun(&response), 0);
    }

    #[test]
    fn maintenance_timeout_keeps_allocation_alive_and_schedules_retry() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        core.start_channel().unwrap();
        let mut wire = [0u8; 2048];
        core.pull_control(&mut wire).unwrap().unwrap();
        let mut inner = core.lock();
        for _ in 0..MAX_TRANSMISSIONS {
            let Some(deadline) = inner.pending.first().map(|pending| pending.next_attempt) else {
                break;
            };
            inner.expire_transactions(deadline);
            inner.controls.clear();
        }
        assert_eq!(inner.state, STATE_READY);
        assert!(inner.pending.is_empty());
        assert!(inner.controls.is_empty());
        assert!(inner.relay.is_some());
        assert_eq!(inner.channel, Some(CHANNEL_NUMBER));
        assert!(inner.allocation_refresh.is_some());
        assert!(inner.allocation_expires_at.is_some());
        assert!(inner.channel_retry.is_some());
        assert!(inner.keepalive.is_some());
        assert!(inner.events.iter().any(|event| {
            event.kind == EVENT_REQUEST_COMPLETE
                && event.method == METHOD_CHANNEL_BIND
                && event.status == RESULT_TIMEOUT
        }));
    }

    #[test]
    fn repeated_channel_maintenance_timeouts_recreate_only_the_allocation() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        while core.pull_event().unwrap().is_some() {}
        let mut wire = [0u8; 2048];

        for attempt in 1..=MAX_CHANNEL_MAINTENANCE_FAILURES {
            core.start_channel().unwrap();
            core.pull_control(&mut wire).unwrap().unwrap();
            let mut inner = core.lock();
            for _ in 0..MAX_TRANSMISSIONS {
                let Some(deadline) = inner.pending.first().map(|pending| pending.next_attempt)
                else {
                    break;
                };
                inner.expire_transactions(deadline);
                inner.controls.clear();
            }

            if attempt < MAX_CHANNEL_MAINTENANCE_FAILURES {
                assert_eq!(inner.state, STATE_READY);
                assert_eq!(inner.channel, Some(CHANNEL_NUMBER));
                assert_eq!(inner.channel_failures, attempt);
                assert!(inner.channel_retry.is_some());
            } else {
                assert_eq!(inner.state, STATE_DESTROYING);
                assert!(inner.pending.is_empty());
                assert!(inner.controls.is_empty());
                assert!(inner.relay.is_some());
                assert!(inner.allocation_expires_at.is_some());
                assert!(inner.events.iter().any(|event| {
                    event.kind == EVENT_CHANNEL_REBIND_EXHAUSTED && event.status == RESULT_TIMEOUT
                }));
            }
        }

        core.graceful_shutdown().unwrap();
        assert_eq!(core.lock().state, STATE_DEALLOCATING);
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let deallocate = Message::decode(&wire[..length]).unwrap();
        assert_eq!(deallocate.method(), METHOD_REFRESH as u16);
        assert_eq!(
            deallocate.attribute(ATTR_LIFETIME).unwrap().value,
            0u32.to_be_bytes()
        );
    }

    fn pull_requests(core: &NativeCore) -> Vec<(u16, [u8; 12])> {
        let mut wire = [0u8; 2048];
        let mut requests = Vec::new();
        while let Some((length, _)) = core.pull_control(&mut wire).unwrap() {
            // a keepalive is a Binding (method 1) since card p3-turn-like-vk, never channel data
            let request = Message::decode(&wire[..length]).unwrap();
            requests.push((request.method(), request.transaction()));
        }
        requests
    }

    /// §1.9: the phone slept, the monotonic clock stood still. On the boot clock the first look at the deadlines after
    /// the wake finds what fell due meanwhile and sends it at once.
    #[test]
    fn boot_clock_fires_overdue_deadlines_on_wake() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        core.poll().unwrap();
        assert!(pull_requests(&core).is_empty(), "nothing is due on a fresh allocation");

        // a short nap: the keepalive Binding that fell due in it goes out, nothing else
        crate::clock::tests::sleep(Duration::from_secs(12));
        core.poll().unwrap();
        let napped = pull_requests(&core);
        assert_eq!(napped.iter().map(|request| u32::from(request.0)).collect::<Vec<_>>(), [METHOD_BINDING]);
        assert!(!core.lock().unverified);

        // past four minutes: the permission and the channel are due (240 s), and the allocation is asked after at once
        crate::clock::tests::sleep(Duration::from_secs(250));
        let wait = core.poll().unwrap().unwrap();
        let requests = turn_requests(&core);
        assert_eq!(
            requests.iter().map(|request| request.0).collect::<Vec<_>>(),
            [METHOD_REFRESH as u16, METHOD_CREATE_PERMISSION as u16, METHOD_CHANNEL_BIND as u16]
        );
        assert!(core.lock().unverified);
        assert!(wait < Duration::from_secs(1), "the next look is the requests' retransmission, not a deadline of the sleep");

        // the relay answers: the allocation is known alive, on its usual schedule again
        let refreshed = MessageBuilder::with_transaction(0x0104, requests[0].1)
            .attribute(ATTR_LIFETIME, &600u32.to_be_bytes())
            .finish_authenticated(&key)
            .unwrap();
        assert_eq!(core.input_stun(&refreshed), 0);
        let inner = core.lock();
        assert!(!inner.unverified);
        assert_eq!(inner.state, STATE_READY);
        let next_refresh = inner.allocation_refresh.unwrap() - Instant::now();
        assert!(next_refresh > Duration::from_secs(539) && next_refresh <= Duration::from_secs(540));
    }

    /// §1.9: any answer of the relay to this allocation ends the doubt, not only the Refresh's: the answer to the
    /// Refresh may be the one that is lost, and the allocation must not end for that.
    #[test]
    fn any_answer_of_the_relay_ends_the_doubt_after_a_sleep() {
        for answered in [METHOD_CREATE_PERMISSION, METHOD_CHANNEL_BIND] {
            let (core, key) = ready_core();
            bind_ready_channel(&core, &key);
            core.poll().unwrap();
            crate::clock::tests::sleep(Duration::from_secs(250));
            core.poll().unwrap();
            let requests = pull_requests(&core);
            assert!(core.lock().unverified);
            let (method, transaction) = requests.iter().find(|request| u32::from(request.0) == answered).unwrap();
            let answer = MessageBuilder::with_transaction(0x0100 | method, *transaction)
                .finish_authenticated(&key)
                .unwrap();
            assert_eq!(core.input_stun(&answer), 0);
            assert!(!core.lock().unverified, "the relay answered request {answered} and is still doubted");
            // the Refresh, unanswered, is now a request to a relay known to be there: retried, the allocation kept
            let mut inner = core.lock();
            while let Some(deadline) = inner
                .pending
                .iter()
                .find(|pending| pending.operation == Operation::Refresh)
                .map(|pending| pending.next_attempt)
            {
                inner.expire_transactions(deadline);
                inner.controls.clear();
            }
            assert_eq!(inner.state, STATE_READY);
            assert!(inner.allocation_refresh.is_some(), "no retry of the Refresh is scheduled");
        }
    }

    /// §1.9: awake, a maintenance request the relay does not answer is retried while the allocation lives (the test
    /// above this one in the file). After a sleep the same silence means the relay, or the NAT before it, forgot the
    /// phone: the allocation ends at once, so its stream is made again when the tunnel is wanted, not after ten minutes.
    #[test]
    fn a_check_unanswered_after_a_sleep_ends_the_allocation() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        core.poll().unwrap();
        crate::clock::tests::sleep(Duration::from_secs(40));
        core.poll().unwrap();
        assert_eq!(turn_requests(&core), [(METHOD_REFRESH as u16, core.lock().pending[0].transaction)]);
        let mut inner = core.lock();
        let asked_at = inner.pending[0].next_attempt;
        let mut given_up_at = asked_at;
        let mut sent = 1;
        while let Some(deadline) = inner.pending.first().map(|pending| pending.next_attempt) {
            inner.expire_transactions(deadline);
            sent += inner.controls.len();
            inner.controls.clear();
            given_up_at = deadline;
        }
        assert_eq!(inner.state, STATE_DESTROYING);
        assert!(inner.allocation_refresh.is_none());
        // sent at 0, 0.2, 0.6 and 1.4 s, given up at 3.0 s: the wait of whoever woke the phone
        assert_eq!(sent, usize::from(UNVERIFIED_TRANSMISSIONS));
        assert_eq!(given_up_at - asked_at, Duration::from_millis(2_800));
    }

    /// The requests of a wake after 250 s asleep (the permission and the channel due), the allocation in doubt:
    /// (method, transaction) of each.
    fn woken_in_doubt(core: &NativeCore, key: &[u8; 16]) -> Vec<(u16, [u8; 12])> {
        bind_ready_channel(core, key);
        core.poll().unwrap();
        crate::clock::tests::sleep(Duration::from_secs(250));
        core.poll().unwrap();
        assert!(core.lock().unverified);
        pull_requests(core)
    }

    fn transaction_of(requests: &[(u16, [u8; 12])], method: u32) -> [u8; 12] {
        requests.iter().find(|request| u32::from(request.0) == method).unwrap().1
    }

    /// The relay's answer to the request [transaction] of [method]: an error [code] (400 → `[4, 0]`), or a success.
    fn answer(core: &NativeCore, key: &[u8; 16], method: u32, transaction: [u8; 12], code: Option<[u8; 2]>) {
        let kind = (if code.is_some() { 0x0110 } else { 0x0100 }) | method as u16;
        let mut message = MessageBuilder::with_transaction(kind, transaction);
        if let Some([class, number]) = code {
            message = message.attribute(ATTR_ERROR_CODE, &[0, 0, class, number]);
        }
        if method == METHOD_REFRESH && code.is_none() {
            message = message.attribute(ATTR_LIFETIME, &600u32.to_be_bytes());
        }
        assert_eq!(core.input_stun(&message.finish_authenticated(key).unwrap()), 0);
    }

    /// The phone test of 2026-11-27: right after a sleep the VK relay refused a CreatePermission with 400, and the
    /// stream ended for it. A refusal is the relay's answer, and it speaks of the request, not of the allocation: the
    /// request is asked once more, the doubt stays, and the Refresh sent with it is still the verdict.
    #[test]
    fn a_permission_the_relay_refuses_in_doubt_is_asked_once_more() {
        let (core, key) = ready_core();
        let requests = woken_in_doubt(&core, &key);
        // three refreshes of the permission had failed before the sleep: asked again out of doubt, the fourth would
        // wait eight seconds. The once-more does not: the stream may be carrying nothing until it is granted
        core.lock().permission_failures = 3;
        let refused_at = Instant::now();
        answer(&core, &key, METHOD_CREATE_PERMISSION, transaction_of(&requests, METHOD_CREATE_PERMISSION), Some([4, 0]));
        {
            let inner = core.lock();
            assert_eq!(inner.state, STATE_READY, "a refused CreatePermission ended an allocation in doubt");
            assert!(inner.unverified, "a refusal says nothing of the allocation: the doubt stays");
            let again = inner.permission_retry.expect("the refused CreatePermission is not asked again");
            assert!(again >= refused_at + MAINTENANCE_RETRY_BASE, "the once-more is sooner than a second");
            assert!(again <= Instant::now() + MAINTENANCE_RETRY_BASE, "the once-more is later than a second");
        }
        // a second later it is asked again, beside the Refresh and the ChannelBind still waiting for their answers
        crate::clock::tests::sleep(MAINTENANCE_RETRY_BASE);
        core.poll().unwrap();
        let again = transaction_of(&pull_requests(&core), METHOD_CREATE_PERMISSION);
        assert_eq!(core.lock().state, STATE_READY);
        // the Refresh's answer ends the doubt, as it did, and the permission the relay now grants is a permission as
        // any: one it refuses at some later refresh is asked again, as ever
        answer(&core, &key, METHOD_REFRESH, transaction_of(&requests, METHOD_REFRESH), None);
        assert!(!core.lock().unverified);
        answer(&core, &key, METHOD_CREATE_PERMISSION, again, None);
        core.lock().start_operation(Operation::Permission, true, 0).unwrap();
        let later = transaction_of(&pull_requests(&core), METHOD_CREATE_PERMISSION);
        answer(&core, &key, METHOD_CREATE_PERMISSION, later, Some([4, 0]));
        let inner = core.lock();
        assert_eq!(inner.state, STATE_READY, "a refusal out of doubt, after the permission was granted, ended the allocation");
        assert!(inner.permission_retry.is_some());
    }

    /// Out of doubt nothing changes: a CreatePermission the relay refuses is asked again after the delay its earlier
    /// failures have grown to, as it was — the second is the once-more's alone.
    #[test]
    fn a_permission_refused_out_of_doubt_keeps_its_delay() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        core.lock().permission_failures = 3;
        core.lock().start_operation(Operation::Permission, true, 0).unwrap();
        let request = transaction_of(&pull_requests(&core), METHOD_CREATE_PERMISSION);
        let refused_at = Instant::now();
        answer(&core, &key, METHOD_CREATE_PERMISSION, request, Some([4, 0]));
        let inner = core.lock();
        assert_eq!(inner.state, STATE_READY);
        assert!(!inner.permission_refused_in_doubt);
        let again = inner.permission_retry.expect("a refused CreatePermission is not asked again");
        assert!(again >= refused_at + Duration::from_secs(8), "the fourth failure in a row is asked again sooner than 8 s");
    }

    /// Once more, and no more: whether the relay's refusal passes is not known, and a stream left without its
    /// permission would stall. Refused again, the allocation ends as it did, and its stream is made again on demand —
    /// with the doubt still on, and after the Refresh's answer has ended it.
    #[test]
    fn a_permission_refused_again_ends_the_allocation() {
        for refresh_answered in [false, true] {
            let (core, key) = ready_core();
            let requests = woken_in_doubt(&core, &key);
            answer(&core, &key, METHOD_CREATE_PERMISSION, transaction_of(&requests, METHOD_CREATE_PERMISSION), Some([4, 0]));
            if refresh_answered {
                answer(&core, &key, METHOD_REFRESH, transaction_of(&requests, METHOD_REFRESH), None);
                assert!(!core.lock().unverified);
            }
            crate::clock::tests::sleep(MAINTENANCE_RETRY_BASE);
            core.poll().unwrap();
            let again = transaction_of(&pull_requests(&core), METHOD_CREATE_PERMISSION);
            assert_eq!(core.lock().state, STATE_READY);
            answer(&core, &key, METHOD_CREATE_PERMISSION, again, Some([4, 0]));
            assert_eq!(
                core.lock().state,
                STATE_DESTROYING,
                "refused twice (the Refresh answered: {refresh_answered}), the allocation stayed"
            );
        }
    }

    /// «Before it has succeeded» is until the relay grants it, not until the next thing that happens to it: the
    /// once-more left unanswered — retried then as any request to a relay known to be there — and refused after that
    /// is still the second refusal.
    #[test]
    fn a_permission_refused_again_after_a_silence_ends_the_allocation() {
        let (core, key) = ready_core();
        let requests = woken_in_doubt(&core, &key);
        answer(&core, &key, METHOD_CREATE_PERMISSION, transaction_of(&requests, METHOD_CREATE_PERMISSION), Some([4, 0]));
        answer(&core, &key, METHOD_REFRESH, transaction_of(&requests, METHOD_REFRESH), None);
        answer(&core, &key, METHOD_CHANNEL_BIND, transaction_of(&requests, METHOD_CHANNEL_BIND), None);
        assert!(!core.lock().unverified);
        crate::clock::tests::sleep(MAINTENANCE_RETRY_BASE);
        core.poll().unwrap();
        pull_requests(&core);
        // the once-more is not answered at all: out of doubt, that is a retry like any other
        let again_at = {
            let mut inner = core.lock();
            while let Some(deadline) = inner.pending.first().map(|pending| pending.next_attempt) {
                inner.expire_transactions(deadline);
                inner.controls.clear();
            }
            assert_eq!(inner.state, STATE_READY);
            inner.permission_retry.expect("an unanswered CreatePermission is not asked again")
        };
        crate::clock::tests::sleep(again_at.saturating_duration_since(Instant::now()));
        core.poll().unwrap();
        let later = transaction_of(&pull_requests(&core), METHOD_CREATE_PERMISSION);
        answer(&core, &key, METHOD_CREATE_PERMISSION, later, Some([4, 0]));
        assert_eq!(core.lock().state, STATE_DESTROYING, "refused, unanswered, refused: the allocation stayed");
    }

    /// The exception is the refused CreatePermission alone. In doubt a Refresh or a ChannelBind the relay refuses, its
    /// 437 to the CreatePermission, an error answer with no code and a CreatePermission it does not answer at all still
    /// end the allocation at once.
    #[test]
    fn in_doubt_nothing_but_a_refused_permission_keeps_the_allocation() {
        for (method, code) in [(METHOD_REFRESH, [4, 0]), (METHOD_CHANNEL_BIND, [5, 8]), (METHOD_CREATE_PERMISSION, [4, 37])] {
            let (core, key) = ready_core();
            let requests = woken_in_doubt(&core, &key);
            answer(&core, &key, method, transaction_of(&requests, method), Some(code));
            assert_eq!(core.lock().state, STATE_DESTROYING, "method {method} refused with {code:?} kept an allocation in doubt");
        }
        // an error answer that names no code is no refusal to read anything from
        let (core, key) = ready_core();
        let requests = woken_in_doubt(&core, &key);
        let nameless = MessageBuilder::with_transaction(0x0118, transaction_of(&requests, METHOD_CREATE_PERMISSION))
            .finish_authenticated(&key)
            .unwrap();
        assert_eq!(core.input_stun(&nameless), 0);
        assert_eq!(core.lock().state, STATE_DESTROYING, "an error answer with no code kept an allocation in doubt");
        // silence in doubt is the end, whoever does not answer: a timeout carries no code
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        let mut inner = core.lock();
        inner.unverified = true;
        inner.complete_failure(Operation::Permission, RESULT_TIMEOUT, 0, Instant::now());
        assert_eq!(inner.state, STATE_DESTROYING);
    }

    /// §1.9: an allocation whose 600 s ran out in the phone's sleep is gone on the relay, and here at the first look.
    #[test]
    fn an_allocation_that_expired_in_a_sleep_ends_on_wake() {
        let (core, key) = ready_core();
        bind_ready_channel(&core, &key);
        core.poll().unwrap();
        crate::clock::tests::sleep(Duration::from_secs(601));
        core.poll().unwrap();
        assert_eq!(core.lock().state, STATE_DESTROYING);
    }

    #[test]
    fn allocation_refresh_is_libwebrtcs_schedule() {
        // a minute before the lifetime the relay granted; half of one under two minutes; 59 minutes past an hour
        for (lifetime, after) in [
            (600, 540_000),
            (3_600, 3_540_000),
            (3_601, 3_540_000),
            (86_400, 3_540_000),
            (120, 60_000),
            (119, 59_500),
            (60, 30_000),
            (1, 500),
        ] {
            assert_eq!(allocation_refresh_after(lifetime), Duration::from_millis(after), "lifetime {lifetime}");
        }
    }

    #[test]
    fn invalid_integrity_keeps_the_existing_transaction_for_retransmission() {
        let (core, _) = ready_core();
        core.start_channel().unwrap();
        let mut wire = [0u8; 2048];
        let (length, _) = core.pull_control(&mut wire).unwrap().unwrap();
        let request = Message::decode(&wire[..length]).unwrap();
        let response = MessageBuilder::with_transaction(0x0109, request.transaction())
            .finish()
            .unwrap();
        assert_eq!(core.input_stun(&response), RESULT_AUTHENTICATION);
        let mut inner = core.lock();
        assert_eq!(inner.pending.len(), 1);
        assert_eq!(inner.pending[0].transaction, request.transaction());
        let deadline = inner.pending[0].next_attempt;
        inner.expire_transactions(deadline);
        assert_eq!(inner.pending.len(), 1);
        assert_eq!(inner.controls.len(), 1);
    }
}
