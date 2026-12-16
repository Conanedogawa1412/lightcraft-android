//! Which CPU cores do what. A phone's cores are not alike: on a Tensor G4, one Cortex-X4 and three Cortex-A720
//! (the fast cores) and four Cortex-A520 (the efficient ones). The engine's image work (raw decoding and
//! demosaicing, the steps that stay on the CPU, the creative effects) runs on a pool of threads kept on the fast
//! cores; file reading and writing, the gallery's thumbnails and the preparation of the neighbouring photos run on
//! threads the app keeps on the efficient cores ([`pin_thread`]).
//!
//! The cores are told apart by their highest frequency (`/sys/devices/system/cpu/cpuN/cpufreq/cpuinfo_max_freq`):
//! those of the slowest cluster are the efficient ones. Where that can't be read (or all cores are alike), every core
//! counts as fast and nothing is pinned.

use std::sync::{Mutex, OnceLock, PoisonError};

/// The cores, by role.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CpuRoles {
    /// The fast cores (the compute pool runs on them).
    pub performance: Vec<u32>,
    /// The efficient cores (files, thumbnails, prefetch).
    pub efficiency: Vec<u32>,
    /// Each core's highest frequency (MHz), in core order (0 when unknown).
    pub max_mhz: Vec<u32>,
    /// The compute pool's threads (Linux thread ids, for the performance hint session).
    pub compute_threads: Vec<i32>,
    /// The compute pool was started on the fast cores; `false`: the default pool (every core).
    pub pinned: bool,
}

static LAYOUT: OnceLock<(Vec<u32>, Vec<u32>, Vec<u32>)> = OnceLock::new();
static COMPUTE_TIDS: Mutex<Vec<i32>> = Mutex::new(Vec::new());
static POOL_PINNED: OnceLock<bool> = OnceLock::new();

/// (fast cores, efficient cores, max MHz per core).
fn layout() -> &'static (Vec<u32>, Vec<u32>, Vec<u32>) {
    LAYOUT.get_or_init(|| {
        let n = std::thread::available_parallelism().map_or(1, std::num::NonZero::get);
        let n = n.max(count_cpus());
        let mhz: Vec<u32> = (0..n)
            .map(|i| {
                std::fs::read_to_string(format!("/sys/devices/system/cpu/cpu{i}/cpufreq/cpuinfo_max_freq"))
                    .ok()
                    .and_then(|s| s.trim().parse::<u64>().ok())
                    .map_or(0, |khz| (khz / 1000) as u32)
            })
            .collect();
        split(&mhz)
    })
}

/// The cores the kernel lists (`/sys/devices/system/cpu/possible`, e.g. `0-7`), which the affinity of this
/// process may hide some of.
fn count_cpus() -> usize {
    std::fs::read_to_string("/sys/devices/system/cpu/possible")
        .ok()
        .and_then(|s| s.trim().rsplit(['-', ',']).next().and_then(|last| last.parse::<usize>().ok()))
        .map_or(0, |last| last + 1)
}

/// Fast and efficient cores from each core's highest frequency: the slowest cluster is the efficient one, unless all
/// are alike or unknown.
fn split(mhz: &[u32]) -> (Vec<u32>, Vec<u32>, Vec<u32>) {
    let all: Vec<u32> = (0..mhz.len() as u32).collect();
    let known: Vec<u32> = mhz.iter().copied().filter(|&f| f > 0).collect();
    let (Some(&lo), Some(&hi)) = (known.iter().min(), known.iter().max()) else { return (all, Vec::new(), mhz.to_vec()) };
    if known.len() != mhz.len() || lo == hi {
        return (all, Vec::new(), mhz.to_vec());
    }
    let (fast, slow): (Vec<u32>, Vec<u32>) = all.iter().partition(|&&i| mhz[i as usize] > lo);
    (fast, slow, mhz.to_vec())
}

/// Start the engine's compute pool (rayon's global pool) on the fast cores, once, before any image work. On a
/// phone without efficient cores (or off Android) the default pool is left as it is.
pub(crate) fn start_compute_pool() {
    POOL_PINNED.get_or_init(|| {
        let (fast, slow, _) = layout();
        if !cfg!(target_os = "android") || slow.is_empty() || fast.is_empty() {
            return false;
        }
        let cores = fast.clone();
        rayon::ThreadPoolBuilder::new()
            .num_threads(cores.len())
            .thread_name(|i| format!("lc-compute-{i}"))
            .start_handler(move |_| {
                pin_current(&cores);
                COMPUTE_TIDS.lock().unwrap_or_else(PoisonError::into_inner).push(current_tid());
            })
            .build_global()
            .is_ok()
    });
}

/// The cores by role, and the compute pool's threads.
pub fn roles() -> CpuRoles {
    let (fast, slow, mhz) = layout();
    CpuRoles {
        performance: fast.clone(),
        efficiency: slow.clone(),
        max_mhz: mhz.clone(),
        compute_threads: COMPUTE_TIDS.lock().unwrap_or_else(PoisonError::into_inner).clone(),
        pinned: POOL_PINNED.get().copied().unwrap_or(false),
    }
}

/// Keep thread `tid` (of this process) on the efficient cores (`efficient`) or the fast ones. `false`: not done
/// (no such cores, or the system refused).
pub fn pin_thread(tid: i32, efficient: bool) -> bool {
    let (fast, slow, _) = layout();
    let cores = if efficient { slow } else { fast };
    !cores.is_empty() && set_affinity(tid, cores)
}

fn pin_current(cores: &[u32]) -> bool {
    set_affinity(0, cores)
}

use lightcraft_android_surface::{current_tid, set_affinity};

#[cfg(test)]
mod tests {
    use super::split;

    #[test]
    fn a_tensor_g4s_cores_split_into_fast_and_efficient() {
        // 4 × A520 at 1.95 GHz, 3 × A720 at 2.6 GHz, 1 × X4 at 3.1 GHz
        let (fast, slow, _) = split(&[1950, 1950, 1950, 1950, 2600, 2600, 2600, 3105]);
        assert_eq!((fast, slow), (vec![4, 5, 6, 7], vec![0, 1, 2, 3]));
    }

    #[test]
    fn alike_or_unknown_cores_are_all_fast() {
        assert_eq!(split(&[2000; 4]).1, Vec::<u32>::new());
        assert_eq!(split(&[2000, 0, 1000, 1000]).0, vec![0, 1, 2, 3]);
        assert_eq!(split(&[]).0, Vec::<u32>::new());
    }
}
