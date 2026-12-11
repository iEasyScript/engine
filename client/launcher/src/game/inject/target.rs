const MAX_ANCESTRY: usize = 8;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) struct Client {
    pub pid: u32,
    pub started: u64,
}

pub(super) fn choose(clients: &[Client], launcher_pid: u32, parent_of: impl Fn(u32) -> Option<u32>) -> Option<u32> {
    clients
        .iter()
        .max_by_key(|client| (descends_from(client.pid, launcher_pid, &parent_of), client.started, client.pid))
        .map(|client| client.pid)
}

pub(super) fn descends_from(pid: u32, ancestor: u32, parent_of: impl Fn(u32) -> Option<u32>) -> bool {
    let mut current = pid;
    for _ in 0..=MAX_ANCESTRY {
        if current == ancestor {
            return true;
        }
        match parent_of(current) {
            Some(parent) if parent != 0 => current = parent,
            _ => return false,
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    fn parents(pairs: &[(u32, u32)]) -> impl Fn(u32) -> Option<u32> {
        let map: HashMap<u32, u32> = pairs.iter().copied().collect();
        move |pid| map.get(&pid).copied()
    }

    #[test]
    fn a_descendant_beats_a_newer_unrelated_client() {
        let clients = [Client { pid: 30, started: 100 }, Client { pid: 40, started: 900 }];
        let tree = parents(&[(30, 20), (20, 10), (40, 1)]);
        assert_eq!(choose(&clients, 10, tree), Some(30));
    }

    #[test]
    fn the_newest_descendant_wins() {
        let clients =
            [Client { pid: 30, started: 100 }, Client { pid: 31, started: 200 }, Client { pid: 50, started: 999 }];
        let tree = parents(&[(30, 10), (31, 10), (50, 1)]);
        assert_eq!(choose(&clients, 10, tree), Some(31));
    }

    #[test]
    fn without_descendants_the_newest_client_wins() {
        let clients = [Client { pid: 30, started: 100 }, Client { pid: 40, started: 900 }];
        assert_eq!(choose(&clients, 10, parents(&[])), Some(40));
        assert_eq!(choose(&[], 10, parents(&[])), None);
    }

    #[test]
    fn the_spawned_process_itself_counts_as_a_descendant() {
        assert!(descends_from(10, 10, parents(&[])));
    }

    #[test]
    fn the_walk_stops_at_pid_zero_and_after_eight_levels() {
        assert!(!descends_from(5, 0, parents(&[(5, 0)])));
        let chain: Vec<(u32, u32)> = (1..=20).map(|pid| (pid + 1, pid)).collect();
        assert!(descends_from(9, 1, parents(&chain)));
        assert!(!descends_from(10, 1, parents(&chain)));
    }
}
