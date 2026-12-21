#include "dx12_pso_cache_internal.h"

#include <cstdio>

namespace dx12mc::psocache {

// ---------------------------------------------------------------------------
// 纯单元自检
// ---------------------------------------------------------------------------
bool selfTest(std::string* outError) {
    auto fail = [outError](const std::string& msg) {
        if (outError) *outError = msg;
        return false;
    };

    // 1) IEEE 802.3 CRC32 标准向量："123456789" == 0xCBF43926
    const char* vec = "123456789";
    const uint32_t gotCrc = crc32(vec, 9);
    if (gotCrc != 0xCBF43926u) {
        return fail("CRC32 vector mismatch: got " + std::to_string(gotCrc));
    }

    // 2) CacheHeader 校验：正常 / magic / version / LUID / driver / CRC bit flip
    const uint8_t samplePayload[] = {0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80};
    CacheHeader id{};
    id.magic = kCacheMagic;
    id.version = kCacheVersion;
    id.headerSize = sizeof(CacheHeader);
    id.adapterLuidLow = 0x11223344u;
    id.adapterLuidHigh = 0x00000005;
    id.vendorId = 0x10DEu;
    id.deviceId = 0x2684u;
    id.subSysId = 0x12345678u;
    id.revision = 0xA1u;
    id.umdDriverVersion = 0x001F0000000F0001ll;
    id.featureLevel = static_cast<uint32_t>(D3D_FEATURE_LEVEL_12_1);
    id.debugFlags = 0u;
    id.payloadSize = sizeof(samplePayload);
    id.payloadCrc32 = crc32(samplePayload, sizeof(samplePayload));

    std::string reason;
    if (!validateCacheHeader(id, id, samplePayload, sizeof(samplePayload), &reason)) {
        return fail("valid header rejected: " + reason);
    }

    {
        CacheHeader bad = id;
        bad.magic ^= 1u;
        if (validateCacheHeader(bad, id, samplePayload, sizeof(samplePayload))) {
            return fail("corrupted magic accepted");
        }
    }
    {
        CacheHeader bad = id;
        bad.version += 1u;
        if (validateCacheHeader(bad, id, samplePayload, sizeof(samplePayload))) {
            return fail("wrong version accepted");
        }
    }
    {
        CacheHeader bad = id;
        bad.adapterLuidLow ^= 0xFFu;
        if (validateCacheHeader(bad, id, samplePayload, sizeof(samplePayload))) {
            return fail("wrong LUID accepted");
        }
    }
    {
        CacheHeader bad = id;
        bad.umdDriverVersion += 1;
        if (validateCacheHeader(bad, id, samplePayload, sizeof(samplePayload))) {
            return fail("wrong driver version accepted");
        }
    }
    {
        uint8_t flipped[sizeof(samplePayload)];
        std::memcpy(flipped, samplePayload, sizeof(samplePayload));
        flipped[3] ^= 0x01u;
        if (validateCacheHeader(id, id, flipped, sizeof(flipped))) {
            return fail("CRC32 bit-flip accepted");
        }
    }

    // 3) Shader Key 敏感性与 define 顺序无关性
    const char* srcA = "float4 main() : SV_Target { return 1; }";
    const char* srcB = "float4 main() : SV_Target { return 0; }";
    const D3D_SHADER_MACRO defs1[] = {{"ALPHA", "1"}, {"BETA", "2"}, {nullptr, nullptr}};
    const D3D_SHADER_MACRO defs2[] = {{"BETA", "2"}, {"ALPHA", "1"}, {nullptr, nullptr}};
    const D3D_SHADER_MACRO defs3[] = {{"ALPHA", "2"}, {"BETA", "2"}, {nullptr, nullptr}};

    const Key128 kBase   = computeShaderKey(srcA, std::strlen(srcA), defs1, "main", "ps_5_0", 0);
    const Key128 kReord  = computeShaderKey(srcA, std::strlen(srcA), defs2, "main", "ps_5_0", 0);
    const Key128 kDefVal = computeShaderKey(srcA, std::strlen(srcA), defs3, "main", "ps_5_0", 0);
    const Key128 kEntry  = computeShaderKey(srcA, std::strlen(srcA), defs1, "main2", "ps_5_0", 0);
    const Key128 kTarget = computeShaderKey(srcA, std::strlen(srcA), defs1, "main", "vs_5_0", 0);
    const Key128 kFlag   = computeShaderKey(srcA, std::strlen(srcA), defs1, "main", "ps_5_0", D3DCOMPILE_DEBUG);
    const Key128 kSrc    = computeShaderKey(srcB, std::strlen(srcB), defs1, "main", "ps_5_0", 0);

    if (kBase != kReord)  return fail("shader key depends on define order");
    if (kBase == kDefVal) return fail("shader key insensitive to define value");
    if (kBase == kEntry)  return fail("shader key insensitive to entryPoint");
    if (kBase == kTarget) return fail("shader key insensitive to target");
    if (kBase == kFlag)   return fail("shader key insensitive to flags");
    if (kBase == kSrc)    return fail("shader key insensitive to source");

    // 4) 原子临时文件读写 + DXBC 存储/读取/损坏拒绝（隔离临时目录，测试后清理）
    wchar_t tempBase[MAX_PATH];
    const DWORD tempLen = GetTempPathW(MAX_PATH, tempBase);
    if (tempLen == 0 || tempLen >= MAX_PATH) {
        return fail("GetTempPathW failed");
    }
    wchar_t uniqueName[96];
    swprintf_s(uniqueName, L"dx12mc_psocache_test_%lu_%llu",
               static_cast<unsigned long>(GetCurrentProcessId()),
               static_cast<unsigned long long>(GetTickCount64()));
    const std::wstring testDir = joinPath(tempBase, uniqueName);
    const std::wstring testDxbcDir = joinPath(testDir, L"dxbc");

    if (!createDirectoriesRecursive(testDxbcDir)) {
        deleteDirectoryRecursive(testDir);
        return fail("failed to create temp test directory");
    }

    bool ok = true;
    std::string testErr;

    // 原子文件 round-trip
    const std::wstring atomicPath = joinPath(testDir, L"atomic_test.bin");
    if (!writeFileAtomic(atomicPath, &id, sizeof(id), samplePayload, sizeof(samplePayload))) {
        ok = false;
        testErr = "writeFileAtomic failed";
    } else {
        std::vector<uint8_t> readBack;
        if (!readFileAll(atomicPath, readBack) ||
            readBack.size() != sizeof(CacheHeader) + sizeof(samplePayload)) {
            ok = false;
            testErr = "atomic round-trip size mismatch";
        } else {
            CacheHeader hdrBack{};
            std::memcpy(&hdrBack, readBack.data(), sizeof(hdrBack));
            if (!validateCacheHeader(hdrBack, id,
                                     readBack.data() + sizeof(CacheHeader),
                                     sizeof(samplePayload), &reason)) {
                ok = false;
                testErr = "atomic round-trip header invalid: " + reason;
            }
        }
    }

    // DXBC 缓存 store / load / corruption rejection
    if (ok) {
        const uint8_t fakeDxbc[] = {'D', 'X', 'B', 'C', 1, 2, 3, 4, 5, 6, 7, 8};
        if (!writeDxbcFile(testDxbcDir, kBase, fakeDxbc, sizeof(fakeDxbc))) {
            ok = false;
            testErr = "writeDxbcFile failed";
        } else {
            std::vector<uint8_t> loaded;
            if (!readDxbcFile(testDxbcDir, kBase, loaded) ||
                loaded.size() != sizeof(fakeDxbc) ||
                std::memcmp(loaded.data(), fakeDxbc, sizeof(fakeDxbc)) != 0) {
                ok = false;
                testErr = "readDxbcFile round-trip mismatch";
            } else {
                // 翻转 payload 最后一字节，验证被拒绝并删除
                const std::wstring entryPath = makeDxbcPath(testDxbcDir, kBase);
                std::vector<uint8_t> raw;
                if (!readFileAll(entryPath, raw) || raw.empty()) {
                    ok = false;
                    testErr = "failed to read dxbc file for corruption test";
                } else {
                    raw.back() ^= 0x80u;
                    writeFileAtomic(entryPath, nullptr, 0, raw.data(), raw.size());
                    if (readDxbcFile(testDxbcDir, kBase, loaded)) {
                        ok = false;
                        testErr = "corrupted dxbc file was accepted";
                    }
                }
            }
        }
    }

    if (ok) {
        ok = selfTestConcurrencyAndStream(testDxbcDir, testErr);
    }

    deleteDirectoryRecursive(testDir);
    if (!ok) return fail(testErr);
    return true;
}

}  // namespace dx12mc::psocache
