//! Card p3-ice-in-channel: one stream's ICE (plan CARD6-ICE §3.3–§3.5). The stream opens with a check to the server in a
//! Send indication and waits up to 1 s for its answer before its ChannelBind; for its life it checks every ~2.5 s while
//! the run's server answers and the screen is on, and answers the server's checks. Neither side ends a stream for a
//! missing answer: a sleeping phone keeps its streams.
//!
//! The credentials are the run's ufrag and the password's ICE key ([`crate::ice`]); every check's id carries the minute
//! it was made (the freshness tag a locked server reads) and is new, as libwebrtc's pings are new transactions.

use crate::ice::{self, IceKey, Look, Message, Pair};
use std::collections::VecDeque;
use std::net::SocketAddr;
use std::sync::{
    Mutex,
    atomic::{AtomicBool, Ordering},
};
use tokio::sync::Notify;

/// The ids of the stream's last checks, any of which an answer may come for (answers cross resends on a slow relay).
const OUTSTANDING: usize = 8;

pub struct StreamIce {
    key: IceKey,
    pair: Pair,
    tie_breaker: [u8; 8],
    network_id: u16,
    peer: SocketAddr,
    look: Look,
    outstanding: Mutex<VecDeque<[u8; 12]>>,
    answered: AtomicBool,
    notify: Notify,
    /// The run's word on checks at the stream's start (plan §3.4): it waits for an answer and resends unless the run
    /// knows its server takes none.
    expects: bool,
}

/// The longest a stream's ChannelBind waits for its first check's answer.
pub const OPENING_WAIT: std::time::Duration = std::time::Duration::from_secs(1);

/// The Unix minute (the tag's slot): the phone's own clock, as F22's «С сервера» request reads it.
fn now_slot() -> u32 {
    let seconds = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |since| since.as_secs());
    u32::try_from(seconds / 60).unwrap_or(u32::MAX)
}

impl StreamIce {
    /// `wrap_key`: the password's (the session's own, as its handshake binding's); `peer`: the server's address.
    /// `look`: the call service of the stream's TURN login, whose client its checks look like.
    pub fn new(wrap_key: &[u8; 32], peer: SocketAddr, look: Look) -> Self {
        let run = crate::call_traffic::run_ice();
        let key = IceKey::of(wrap_key);
        Self {
            pair: key.pair(run.c, look),
            look,
            key,
            tie_breaker: run.tie_breaker,
            network_id: run.network_id,
            peer,
            outstanding: Mutex::new(VecDeque::with_capacity(OUTSTANDING)),
            answered: AtomicBool::new(false),
            notify: Notify::new(),
            expects: crate::call_traffic::ice_word() != crate::call_traffic::IceWord::Old,
        }
    }

    /// How long the ChannelBind waits for the first check's answer.
    pub fn opening_wait(&self) -> std::time::Duration {
        if self.expects { OPENING_WAIT } else { std::time::Duration::ZERO }
    }

    /// Whether an unanswered check goes again while the handshake runs (not toward a server the run knows is old).
    pub fn resends(&self) -> bool {
        self.expects && !self.answered()
    }

    pub fn peer(&self) -> SocketAddr {
        self.peer
    }

    /// A new check; its id is kept for its answer. `nominate`: the check right after the first answer (VK's 0xC001).
    pub fn check(&self, nominate: bool) -> Vec<u8> {
        let id = ice::client_transaction(&self.key, &rand::random::<[u8; 8]>(), now_slot());
        {
            let mut outstanding = self.outstanding.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            if outstanding.len() == OUTSTANDING {
                outstanding.pop_front();
            }
            outstanding.push_back(id);
        }
        ice::client_check(&self.pair, &id, &self.tie_breaker, self.network_id, nominate, self.look)
    }

    pub fn look(&self) -> Look {
        self.look
    }

    /// Whether an answered pair gets its own nominating check (VK's app's 0xC001); a browser nominates on every check.
    pub fn nominates(&self) -> bool {
        !self.look.browser()
    }

    /// Whether a check of this stream's was answered (the server takes checks).
    pub fn answered(&self) -> bool {
        self.answered.load(Ordering::Acquire)
    }

    /// Card p3-server-gone: a new handshake on this allocation after the run waited for its server — a restarted server
    /// knows the address no more, and under its lock takes a hello only from one a fresh check opened: the stream checks
    /// as at its opening, again until answered. Returns the check that goes first, unless the run knows the server is old.
    pub fn reopen(&self) -> Option<Vec<u8>> {
        self.answered.store(false, Ordering::Release);
        self.expects.then(|| self.check(false))
    }

    /// Completes when an answer comes (or came since the last wait: the permit is kept).
    pub async fn answer_came(&self) {
        self.notify.notified().await;
    }

    /// A STUN message the stream got from the server (out of a Data indication or the channel): an answer to one of its
    /// checks is taken; a check of the server's gets its answer, returned to be sent; anything else is dropped.
    pub fn input(&self, packet: &[u8]) -> Option<Vec<u8>> {
        let message = Message::parse(packet)?;
        match message.kind {
            // verified before its id is taken: an answer forged with a seen id must not use it up
            ice::BINDING_SUCCESS if message.verify(&self.pair.ps) => {
                let known = {
                    let mut outstanding = self.outstanding.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
                    let index = outstanding.iter().position(|id| *id == message.transaction);
                    index.and_then(|index| outstanding.remove(index)).is_some()
                };
                if known && !self.answered.swap(true, Ordering::AcqRel) {
                    self.notify.notify_one();
                }
                None
            }
            // the server's check: USERNAME `C:S`, keyed by the client's pwd; the answer names where it came from (the
            // server's address, through the relay)
            ice::BINDING_REQUEST
                if message.ufrags() == Some((&self.pair.c[..], self.pair.s())) && message.verify(&self.pair.pc) =>
            {
                Some(ice::answer(&message.transaction, self.peer, &self.pair.pc))
            }
            _ => None,
        }
    }

    /// A Data indication from the TURN server: its data, when it came from the server, to [`Self::input`]. Before the
    /// channel is bound only answers come this way (the server checks only a session's address).
    pub fn input_indication(&self, packet: &[u8]) {
        let Some(message) = Message::parse(packet) else {
            return;
        };
        if message.kind != ice::DATA_INDICATION || message.xor_peer_address() != Some(self.peer) {
            return;
        }
        if let Some(data) = message.data() {
            let _ = self.input(data);
        }
    }

    #[cfg(test)]
    pub fn pair(&self) -> &Pair {
        &self.pair
    }

    #[cfg(test)]
    pub fn key(&self) -> &IceKey {
        &self.key
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stream() -> StreamIce {
        StreamIce::new(&[3u8; 32], "198.51.100.20:4433".parse().unwrap(), Look::Vk)
    }

    #[test]
    fn a_check_is_vks_and_fresh_and_its_answer_is_taken_once_verified() {
        let ice = stream();
        let check = ice.check(false);
        let message = Message::parse(&check).unwrap();
        assert!(message.verify(&ice.pair().ps));
        assert!(message.is_controlling());
        let slot = ice.key().slot_of(&message.transaction, now_slot()).unwrap();
        assert!(ice::fresh(slot, now_slot()));
        assert_eq!(ice.check(true).len(), 112, "the nominating check");
        // a forged answer (another pwd) and one to an id never sent are dropped
        let mapped: SocketAddr = "203.0.113.1:5000".parse().unwrap();
        assert!(ice.input(&ice::answer(&message.transaction, mapped, &ice.pair().pc)).is_none());
        assert!(!ice.answered());
        assert!(ice.input(&ice::answer(&[b'A'; 12], mapped, &ice.pair().ps)).is_none());
        assert!(!ice.answered());
        assert!(ice.input(&ice::answer(&message.transaction, mapped, &ice.pair().ps)).is_none());
        assert!(ice.answered());
    }

    #[test]
    fn the_servers_check_is_answered_and_nothing_else() {
        let ice = stream();
        let pair = *ice.pair();
        let check = ice::server_check(&pair, &ice::drawn_transaction(&[1; 12]), &[9; 8], 2, Look::Vk);
        let answer = ice.input(&check).expect("answered");
        let message = Message::parse(&answer).unwrap();
        assert_eq!(message.kind, ice::BINDING_SUCCESS);
        assert!(message.verify(&pair.pc));
        assert_eq!(message.xor_mapped_address(), Some(ice.peer()));
        // another run's ufrags, or the client's own check echoed, get nothing
        let other = IceKey::of(&[3u8; 32]).pair(*b"zzzz", Look::Vk);
        assert!(ice.input(&ice::server_check(&other, &ice::drawn_transaction(&[2; 12]), &[9; 8], 2, Look::Vk)).is_none());
        assert!(ice.input(&ice.check(false)).is_none());
        assert!(ice.input(b"\x80\x6f garbage").is_none());
    }

    #[test]
    fn an_answer_in_a_data_indication_counts_only_from_the_server() {
        let ice = stream();
        let id = Message::parse(&ice.check(false)).unwrap().transaction;
        let answer = ice::answer(&id, "203.0.113.1:5000".parse().unwrap(), &ice.pair().ps);
        let stranger: SocketAddr = "198.51.100.99:4433".parse().unwrap();
        ice.input_indication(&ice::data_indication(&ice::drawn_transaction(&[4; 12]), stranger, &answer));
        assert!(!ice.answered());
        ice.input_indication(&ice::data_indication(&ice::drawn_transaction(&[5; 12]), ice.peer(), &answer));
        assert!(ice.answered());
    }

    /// M1: a Dion login's stream checks as a browser to Dion's SFU (USERNAME `S16:C4`, USE-CANDIDATE, no VK attribute)
    /// and answers the SFU's checks; it sends no separate nominating check.
    #[test]
    fn a_dion_stream_checks_as_a_browser_to_an_sfu() {
        let ice = StreamIce::new(&[3u8; 32], "198.51.100.20:4433".parse().unwrap(), Look::Dion);
        assert!(!ice.nominates());
        let check = ice.check(false);
        let message = Message::parse(&check).unwrap();
        assert_eq!(Look::of_check(&message), Look::Dion);
        assert_eq!(message.ufrags().unwrap().0.len(), ice::SFU_UFRAG_LEN);
        let pair = *ice.pair();
        let sfu = ice::server_check(&pair, &ice::drawn_transaction(&[1; 12]), &[9; 8], 2, Look::Dion);
        assert!(ice.input(&sfu).is_some_and(|answer| Message::parse(&answer).is_some_and(|m| m.verify(&pair.pc))));
    }
}
