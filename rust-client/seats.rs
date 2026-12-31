//! A bound on what the direct relay holds at once: when every seat is taken, the one silent for longest is closed for the
//! new one. Sending the new one through the tunnel instead would open a direct site from the server's address.
use std::{
    pin::Pin,
    sync::{
        Arc, Mutex, MutexGuard, PoisonError,
        atomic::{AtomicU64, Ordering},
    },
    task::{Context, Poll},
    time::Instant,
};
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio_util::sync::CancellationToken;

pub(crate) struct Seats {
    most: usize,
    since: Instant,
    taken: Mutex<Vec<Arc<Seat>>>,
}

pub(crate) struct Seat {
    since: Instant,
    /// When data last went either way, in milliseconds after `since`.
    last: AtomicU64,
    closed: CancellationToken,
}

impl Seats {
    pub(crate) fn new(most: usize) -> Arc<Self> {
        Arc::new(Self { most: most.max(1), since: Instant::now(), taken: Mutex::new(Vec::new()) })
    }

    fn lock(&self) -> MutexGuard<'_, Vec<Arc<Seat>>> {
        self.taken.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub(crate) fn take(&self) -> Arc<Seat> {
        let seat = Arc::new(Seat { since: self.since, last: AtomicU64::new(0), closed: CancellationToken::new() });
        seat.used();
        let mut taken = self.lock();
        while taken.len() >= self.most {
            let Some(oldest) = (0..taken.len()).min_by_key(|&index| taken[index].last.load(Ordering::Relaxed)) else {
                break;
            };
            taken.remove(oldest).closed.cancel();
        }
        taken.push(seat.clone());
        seat
    }

    pub(crate) fn leave(&self, seat: &Arc<Seat>) {
        self.lock().retain(|held| !Arc::ptr_eq(held, seat));
    }

    #[cfg(test)]
    pub(crate) fn count(&self) -> usize {
        self.lock().len()
    }
}

impl Seat {
    pub(crate) fn used(&self) {
        self.last.store(self.since.elapsed().as_millis() as u64, Ordering::Relaxed);
    }

    /// Returns when the seat was given to another.
    pub(crate) async fn closed(&self) {
        self.closed.cancelled().await;
    }
}

/// Until `seat` is given to another; for ever without one.
pub(crate) async fn given_away(seat: Option<&Arc<Seat>>) {
    match seat {
        Some(seat) => seat.closed().await,
        None => std::future::pending().await,
    }
}

/// A connection that says on its seat when data went through it. The app's empty packets (it answers keepalives) do not.
pub(crate) struct Seated<S> {
    pub(crate) stream: S,
    pub(crate) seat: Option<Arc<Seat>>,
}

impl<S> Seated<S> {
    fn used(&self) {
        if let Some(seat) = &self.seat {
            seat.used();
        }
    }
}

impl<S: AsyncRead + Unpin> AsyncRead for Seated<S> {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<std::io::Result<()>> {
        let before = buf.filled().len();
        let read = Pin::new(&mut self.stream).poll_read(cx, buf);
        if buf.filled().len() > before {
            self.used();
        }
        read
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for Seated<S> {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &[u8]) -> Poll<std::io::Result<usize>> {
        let written = Pin::new(&mut self.stream).poll_write(cx, buf);
        if matches!(written, Poll::Ready(Ok(1..))) {
            self.used();
        }
        written
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.stream).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.stream).poll_shutdown(cx)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    #[test]
    fn a_full_house_closes_the_one_silent_for_longest() {
        let seats = Seats::new(2);
        let first = seats.take();
        std::thread::sleep(Duration::from_millis(5));
        let second = seats.take();
        std::thread::sleep(Duration::from_millis(5));
        first.used();
        let third = seats.take();
        assert!(second.closed.is_cancelled());
        assert!(!first.closed.is_cancelled() && !third.closed.is_cancelled());
        assert_eq!(seats.count(), 2);
        // the closed one's own end takes nobody's seat
        seats.leave(&second);
        assert_eq!(seats.count(), 2);
        seats.leave(&first);
        assert_eq!(seats.count(), 1);
    }

    #[tokio::test]
    async fn only_data_counts_as_use() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let seats = Seats::new(1);
        let seat = seats.take();
        let (near, mut far) = tokio::io::duplex(64);
        let mut near = Seated { stream: near, seat: Some(seat.clone()) };
        let read = |seat: &Seat| seat.last.load(Ordering::Relaxed);
        let start = read(&seat);
        tokio::time::sleep(Duration::from_millis(20)).await;
        near.flush().await.unwrap();
        assert_eq!(read(&seat), start);
        near.write_all(b"up").await.unwrap();
        let written = read(&seat);
        assert!(written > start);
        tokio::time::sleep(Duration::from_millis(20)).await;
        far.write_all(b"down").await.unwrap();
        near.read_exact(&mut [0; 4]).await.unwrap();
        assert!(read(&seat) > written);
    }
}
