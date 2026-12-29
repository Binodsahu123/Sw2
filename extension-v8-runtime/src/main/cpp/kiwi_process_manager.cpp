#include "kiwi_process_manager.h"
#include "kiwi_extension_registry.h"
#include "kiwi_message_router.h"
#include "kiwi_extension_api_dispatcher.h"
#include "kiwi_permission_gate.h"
#include "kiwi_os_signal_guard.h"
#include "kiwi_service_worker_task_queue.h"
#include "kiwi_url_loader_factory.h"
#include "v8_isolate_manager.h"
#include "v8_jni.h"

#include <algorithm>
#include <chrono>
#include <fstream>
#include <sstream>
#include <unistd.h>
#include <vector>

namespace orion::v8runtime {

KiwiProcessManager& KiwiProcessManager::GetInstance() {
    static KiwiProcessManager* instance = new KiwiProcessManager();
    return *instance;
}

uint64_t KiwiProcessManager::NowMs() {
    using namespace std::chrono;
    return static_cast<uint64_t>(
        duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count());
}

uint64_t KiwiProcessManager::ReadSystemTotalRamMb() {
    std::ifstream meminfo("/proc/meminfo");
    if (!meminfo.is_open()) return 4096ULL;
    std::string line;
    while (std::getline(meminfo, line)) {
        if (line.rfind("MemTotal:", 0) == 0) {
            std::istringstream iss(line.substr(9));
            uint64_t kb = 0;
            if (iss >> kb) {
                return kb / 1024ULL;
            }
            break;
        }
    }
    return 4096ULL;
}

void KiwiProcessManager::InitializeProcessHost(const std::string& crashBreadcrumbPath) {
    if (!crashBreadcrumbPath.empty()) {
        kiwi_signal_guard_install(crashBreadcrumbPath.c_str());
    } else if (!kiwi_signal_guard_is_installed()) {
        kiwi_signal_guard_install("");
    }

    if (m_initialized.exchange(true)) {
        return;
    }

    m_watchdogRunning.store(true);
    m_watchdogThread = std::thread(&KiwiProcessManager::WatchdogLoop, this);
    LOGI("[KiwiProcessManager] Isolated :v8worker native OS host initialized (pid=%d, 64bit=%d, totalRamMb=%llu)",
         static_cast<int>(::getpid()),
         sizeof(void*) == 8 ? 1 : 0,
         static_cast<unsigned long long>(ReadSystemTotalRamMb()));
}

void KiwiProcessManager::ShutdownProcessHost() {
    if (!m_initialized.exchange(false)) return;
    {
        std::lock_guard<std::mutex> lock(m_watchdogMutex);
        m_watchdogRunning.store(false);
        m_activeLeases.clear();
    }
    m_watchdogCv.notify_all();
    if (m_watchdogThread.joinable()) {
        m_watchdogThread.join();
    }
    KiwiMessageRouter::GetInstance().ClearAll();
    KiwiServiceWorkerTaskQueue::GetInstance().ClearAll();
    KiwiUrlLoaderFactory::GetInstance().ClearAll();
    KiwiPermissionGate::GetInstance().ClearAll();
    KiwiExtensionRegistry::GetInstance().ClearAll();
    kiwi_signal_guard_clear_context();
}

int32_t KiwiProcessManager::ResolveAdaptiveHeapLimitMb(int32_t requestedMb) const {
    const bool is64Bit = (sizeof(void*) == 8);
    const uint64_t totalRamMb = ReadSystemTotalRamMb();

    int32_t maxCapMb = is64Bit ? 384 : 128;
    if (is64Bit && totalRamMb >= 6144ULL) {
        maxCapMb = 512;
    } else if (totalRamMb <= 2048ULL) {
        maxCapMb = is64Bit ? 192 : 80;
    }

    int32_t base = requestedMb > 0 ? requestedMb : (is64Bit ? 256 : 96);
    if (is64Bit && totalRamMb >= 6144ULL && base == 256) {
        base = 384;
    }
    return std::clamp(base, 32, maxCapMb);
}

uint64_t KiwiProcessManager::BeginExecutionWatchdog(const std::string& extensionId,
                                                    int32_t generationId,
                                                    const char* stage,
                                                    uint64_t timeoutMs) {
    kiwi_signal_guard_set_context(extensionId.c_str(), generationId, stage ? stage : "exec");
    if (!m_initialized.load()) {
        InitializeProcessHost("");
    }
    const uint64_t leaseId = m_nextLeaseId.fetch_add(1, std::memory_order_relaxed);
    ActiveLease lease;
    lease.leaseId = leaseId;
    lease.extensionId = extensionId;
    lease.generationId = generationId;
    lease.stage = stage ? stage : "exec";
    // Allow up to Chromium MV3's 5-minute single continuous task limit (300000 ms).
    lease.timeoutMs = std::clamp<uint64_t>(timeoutMs, 2000ULL, 300000ULL);
    lease.deadlineMs = NowMs() + lease.timeoutMs;
    lease.terminated = false;

    {
        std::lock_guard<std::mutex> lock(m_watchdogMutex);
        m_activeLeases[leaseId] = std::move(lease);
    }
    m_watchdogCv.notify_one();
    return leaseId;
}

void KiwiProcessManager::EndExecutionWatchdog(uint64_t leaseId) {
    if (leaseId > 0) {
        std::lock_guard<std::mutex> lock(m_watchdogMutex);
        m_activeLeases.erase(leaseId);
    }
    kiwi_signal_guard_clear_context();
}

void KiwiProcessManager::WatchdogLoop() {
    while (m_watchdogRunning.load()) {
        struct ExpiredLeaseTarget {
            std::string extensionId;
            int32_t generationId;
            std::string stage;
            uint64_t timeoutMs;
        };
        std::vector<ExpiredLeaseTarget> expired;
        {
            std::unique_lock<std::mutex> lock(m_watchdogMutex);
            m_watchdogCv.wait_for(lock, std::chrono::milliseconds(500), [this] {
                return !m_watchdogRunning.load();
            });
            if (!m_watchdogRunning.load()) break;

            const uint64_t now = NowMs();
            for (auto& kv : m_activeLeases) {
                if (!kv.second.terminated && now >= kv.second.deadlineMs) {
                    kv.second.terminated = true;
                    expired.push_back(ExpiredLeaseTarget{
                        kv.second.extensionId,
                        kv.second.generationId,
                        kv.second.stage,
                        kv.second.timeoutMs
                    });
                }
            }
        }

        for (const auto& target : expired) {
            m_watchdogTerminations.fetch_add(1, std::memory_order_relaxed);
            LOGE("[KiwiProcessManager] Native CPU watchdog triggered for extension=%s gen=%d stage=%s timeoutMs=%llu; forcing V8 TerminateExecution()",
                 target.extensionId.c_str(), target.generationId, target.stage.c_str(),
                 static_cast<unsigned long long>(target.timeoutMs));
            V8IsolateManager::GetInstance().TerminateWorkerExecution(target.extensionId, target.generationId);
            KiwiExtensionRegistry::GetInstance().TransitionState(
                target.extensionId, target.generationId, KiwiWorkerLifecycleState::CRASHED, "NATIVE_CPU_WATCHDOG_TIMEOUT");
            DispatchWorkerError(
                target.extensionId,
                target.generationId,
                std::string("NATIVE_CPU_WATCHDOG_TIMEOUT: Execution in stage=") + target.stage +
                    " exceeded " + std::to_string(target.timeoutMs) + "ms [kiwi_process_manager.cpp:157]");
        }
    }
}

bool KiwiProcessManager::TeardownExtensionImmediately(const std::string& extensionId,
                                                      bool markDisabled) {
    if (extensionId.empty()) return false;
    KiwiServiceWorkerTaskQueue::GetInstance().DeactivateExtension(extensionId);
    KiwiMessageRouter::GetInstance().CloseAllPortsForExtension(extensionId);
    KiwiUrlLoaderFactory::GetInstance().UnregisterExtensionRoot(extensionId);
    KiwiPermissionGate::GetInstance().RemoveExtension(extensionId);

    const bool stopped = V8IsolateManager::GetInstance().StopWorker(extensionId);
    if (markDisabled) {
        KiwiExtensionRegistry::GetInstance().MarkDisabled(extensionId);
    } else {
        KiwiExtensionRegistry::GetInstance().RemoveExtension(extensionId);
    }
    LOGI("[KiwiProcessManager] Immediate teardown complete for %s (markDisabled=%d, isolateStopped=%d)",
         extensionId.c_str(), markDisabled ? 1 : 0, stopped ? 1 : 0);
    return stopped;
}

void KiwiProcessManager::HandleSystemMemoryPressure() {
    auto records = KiwiExtensionRegistry::GetInstance().SnapshotAll();
    for (const auto& rec : records) {
        if (rec.state == KiwiWorkerLifecycleState::RUNNING) {
            V8IsolateManager::GetInstance().NotifyWorkerLowMemory(rec.extensionId, rec.generationId);
        }
    }
}

std::string KiwiProcessManager::GetLastCrashBreadcrumb() const {
    char buf[1024];
    const size_t n = kiwi_signal_guard_read_last_breadcrumb(buf, sizeof(buf));
    return n > 0 ? std::string(buf, n) : std::string();
}

bool KiwiProcessManager::ClearCrashBreadcrumb() {
    return kiwi_signal_guard_clear_breadcrumb_file() != 0;
}

std::string KiwiProcessManager::BuildProcessTelemetryJson() const {
    std::ostringstream oss;
    oss << "{\"pid\":" << static_cast<int>(::getpid())
        << ",\"arch64\":" << (sizeof(void*) == 8 ? "true" : "false")
        << ",\"totalRamMb\":" << ReadSystemTotalRamMb()
        << ",\"signalGuardInstalled\":" << (kiwi_signal_guard_is_installed() ? "true" : "false")
        << ",\"watchdogTerminations\":" << m_watchdogTerminations.load()
        << ",\"activePorts\":" << KiwiMessageRouter::GetInstance().TotalActivePorts()
        << ",\"apiFastPathCalls\":" << KiwiExtensionApiDispatcher::GetFastPathCount()
        << ",\"apiRejectedCalls\":" << KiwiExtensionApiDispatcher::GetRejectedCount()
        << ",\"apiForwardedCalls\":" << KiwiExtensionApiDispatcher::GetForwardedCount()
        << ",\"registry\":" << KiwiExtensionRegistry::GetInstance().BuildDiagnosticsJson()
        << "}";
    return oss.str();
}

ScopedKiwiExecutionGuard::ScopedKiwiExecutionGuard(const std::string& extensionId,
                                                   int32_t generationId,
                                                   const char* stage,
                                                   uint64_t timeoutMs) {
    m_leaseId = KiwiProcessManager::GetInstance().BeginExecutionWatchdog(
        extensionId, generationId, stage, timeoutMs);
}

ScopedKiwiExecutionGuard::~ScopedKiwiExecutionGuard() {
    KiwiProcessManager::GetInstance().EndExecutionWatchdog(m_leaseId);
}

} // namespace orion::v8runtime
