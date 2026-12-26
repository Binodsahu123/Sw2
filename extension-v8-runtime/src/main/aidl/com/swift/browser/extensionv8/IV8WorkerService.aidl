package com.swift.browser.extensionv8;

import android.os.Bundle;
import com.swift.browser.extensionv8.IV8WorkerHostCallback;

interface IV8WorkerService {
    void setHostCallback(IV8WorkerHostCallback callback);
    boolean ensureReady();
    String getBackendStatus();
    String getV8Version();
    String getRuntimeVersion();
    String getHeaderVersion();
    String getV8GitRevision();
    String getV8BuildInfo();
    oneway void startWorker(
        String extensionId,
        String scriptPath,
        int generationId,
        String bootstrapOrPath,
        boolean bootstrapIsFile,
        String scriptOrPath,
        boolean scriptIsFile,
        boolean isModule,
        boolean isPrivate,
        String moduleBlobOrPath,
        boolean moduleBlobIsFile,
        String extensionRootPath,
        int maxHeapMemoryMb
    );
    oneway void evaluateEvent(
        String extensionId,
        int generationId,
        String eventId,
        String eventName,
        String payloadOrPath,
        boolean isFilePath
    );
    oneway void resolveHostCall(
        String extensionId,
        int generationId,
        String requestId,
        String resultOrPath,
        boolean isFilePath,
        String errorMsg
    );
    oneway void resolveHostCallBundle(
        String extensionId,
        int generationId,
        String requestId,
        in Bundle resultBundle,
        String errorMsg
    );
    boolean scheduleNativeTimer(String extensionId, int generationId, boolean isInterval, long delayMs, int timerId);
    boolean clearNativeTimer(String extensionId, int generationId, int timerId);
    oneway void terminateWorker(String extensionId, int generationId);
    oneway void notifyLowMemory(String extensionId, int generationId);
    oneway void stopWorker(String extensionId);
    oneway void stopAll();
    boolean isWorkerRunning(String extensionId);
    int getWorkerGeneration(String extensionId);
    long getHeapUsage(String extensionId);
    oneway void configureExtensionPolicy(
        String extensionId,
        String permissionsJson,
        String hostPatternsJson,
        String manifestOrPath,
        boolean manifestIsFile,
        String messagesOrPath,
        boolean messagesIsFile
    );
    oneway void updateExtensionPermissions(
        String extensionId,
        String permissionsJson,
        String hostPatternsJson,
        boolean allowedInPrivate,
        boolean allowedFileSchemeAccess
    );
    oneway void clearExtensionPolicy(String extensionId);
    oneway void configureExtensionPolicyWithBlocks(
        String extensionId,
        String permissionsJson,
        String hostPatternsJson,
        String manifestOrPath,
        boolean manifestIsFile,
        String messagesOrPath,
        boolean messagesIsFile,
        String blockedHostPatternsJson,
        String blockedPermissionsJson
    );
    oneway void updateExtensionPermissionsWithBlocks(
        String extensionId,
        String permissionsJson,
        String hostPatternsJson,
        boolean allowedInPrivate,
        boolean allowedFileSchemeAccess,
        String blockedHostPatternsJson,
        String blockedPermissionsJson
    );
}
