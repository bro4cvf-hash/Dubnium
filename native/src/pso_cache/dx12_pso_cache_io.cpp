#include "dx12_pso_cache_internal.h"

#include <algorithm>
#include <cstdio>

namespace dx12mc::psocache {

// ---------------------------------------------------------------------------
// 字符编码与路径工具
// ---------------------------------------------------------------------------
std::string wideToUtf8(const std::wstring& w) {
    if (w.empty()) return {};
    const int needed = WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()),
                                           nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(static_cast<size_t>(needed), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), static_cast<int>(w.size()),
                        out.data(), needed, nullptr, nullptr);
    return out;
}

std::wstring ensureTrailingBackslash(std::wstring path) {
    if (!path.empty() && path.back() != L'\\' && path.back() != L'/') {
        path.push_back(L'\\');
    }
    return path;
}

std::wstring joinPath(const std::wstring& dir, const std::wstring& leaf) {
    return ensureTrailingBackslash(dir) + leaf;
}

bool createDirectoriesRecursive(const std::wstring& dirPath) {
    if (dirPath.empty()) return false;
    std::wstring path = dirPath;
    // 归一化分隔符
    for (wchar_t& ch : path) {
        if (ch == L'/') ch = L'\\';
    }
    // 去除末尾分隔符（保留盘符根 "C:\\"）
    while (path.size() > 3 && path.back() == L'\\') {
        path.pop_back();
    }

    DWORD attr = GetFileAttributesW(path.c_str());
    if (attr != INVALID_FILE_ATTRIBUTES) {
        return (attr & FILE_ATTRIBUTE_DIRECTORY) != 0;
    }

    // 从盘符或 UNC 前缀之后逐级创建
    size_t start = 0;
    if (path.size() >= 2 && path[1] == L':') {
        start = 3;
    } else if (path.size() >= 2 && path[0] == L'\\' && path[1] == L'\\') {
        // Skip \\server\share
        size_t s1 = path.find(L'\\', 2);
        if (s1 == std::wstring::npos) return false;
        size_t s2 = path.find(L'\\', s1 + 1);
        start = (s2 == std::wstring::npos) ? path.size() : (s2 + 1);
    }

    for (size_t i = start; i <= path.size(); ++i) {
        if (i == path.size() || path[i] == L'\\') {
            std::wstring sub = path.substr(0, i);
            if (!sub.empty()) {
                if (!CreateDirectoryW(sub.c_str(), nullptr)) {
                    const DWORD err = GetLastError();
                    if (err != ERROR_ALREADY_EXISTS) {
                        return false;
                    }
                }
            }
        }
    }
    attr = GetFileAttributesW(path.c_str());
    return attr != INVALID_FILE_ATTRIBUTES && (attr & FILE_ATTRIBUTE_DIRECTORY) != 0;
}

bool getEnvVarW(const wchar_t* name, std::wstring& out) {
    out.clear();
    const DWORD needed = GetEnvironmentVariableW(name, nullptr, 0);
    if (needed == 0) return false;
    std::wstring buf(needed, L'\0');
    const DWORD written = GetEnvironmentVariableW(name, buf.data(), needed);
    if (written == 0 || written >= needed) return false;
    buf.resize(written);
    out = std::move(buf);
    return !out.empty();
}

bool isDirectoryWritable(const std::wstring& dir) {
    if (!createDirectoriesRecursive(dir)) return false;
    const DWORD pid = GetCurrentProcessId();
    const DWORD tid = GetCurrentThreadId();
    wchar_t probeName[96];
    swprintf_s(probeName, L".write_probe.%lu.%lu", static_cast<unsigned long>(pid),
               static_cast<unsigned long>(tid));
    const std::wstring probePath = joinPath(dir, probeName);
    HANDLE h = CreateFileW(probePath.c_str(), GENERIC_WRITE, 0, nullptr,
                           CREATE_ALWAYS, FILE_ATTRIBUTE_TEMPORARY, nullptr);
    if (h == INVALID_HANDLE_VALUE) {
        return false;
    }
    CloseHandle(h);
    DeleteFileW(probePath.c_str());
    return true;
}

std::wstring resolveCacheDir(const wchar_t* overrideDir) {
    if (overrideDir && overrideDir[0] != L'\0') {
        std::wstring d(overrideDir);
        if (isDirectoryWritable(d)) return ensureTrailingBackslash(d);
    }
    std::wstring envDir;
    if (getEnvVarW(L"DX12_CACHE_DIR", envDir)) {
        if (isDirectoryWritable(envDir)) return ensureTrailingBackslash(envDir);
    }
    std::wstring localAppData;
    if (getEnvVarW(L"LOCALAPPDATA", localAppData)) {
        std::wstring d = joinPath(joinPath(localAppData, L"DirectXmod"), L"cache");
        if (isDirectoryWritable(d)) return ensureTrailingBackslash(d);
    }
    return {};
}

// ---------------------------------------------------------------------------
// 原子崩溃安全文件读写
// ---------------------------------------------------------------------------
bool writeFileAtomic(const std::wstring& dstPath,
                     const void* header,
                     size_t headerSize,
                     const void* payload,
                     size_t payloadSize) {
    const DWORD pid = GetCurrentProcessId();
    const DWORD tid = GetCurrentThreadId();
    wchar_t suffix[64];
    swprintf_s(suffix, L".tmp.%lu.%lu", static_cast<unsigned long>(pid),
               static_cast<unsigned long>(tid));
    const std::wstring tmpPath = dstPath + suffix;

    HANDLE hFile = CreateFileW(tmpPath.c_str(), GENERIC_WRITE, 0, nullptr,
                               CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) {
        return false;
    }

    auto writeAll = [hFile](const void* data, size_t size) -> bool {
        const uint8_t* p = static_cast<const uint8_t*>(data);
        size_t remaining = size;
        while (remaining > 0) {
            const DWORD chunk = static_cast<DWORD>(
                std::min<size_t>(remaining, 64u * 1024u * 1024u));
            DWORD written = 0;
            if (!WriteFile(hFile, p, chunk, &written, nullptr) || written != chunk) {
                return false;
            }
            p += written;
            remaining -= written;
        }
        return true;
    };

    bool ok = true;
    if (header && headerSize > 0) ok = writeAll(header, headerSize);
    if (ok && payload && payloadSize > 0) ok = writeAll(payload, payloadSize);
    if (ok) ok = (FlushFileBuffers(hFile) != FALSE);

    CloseHandle(hFile);

    if (!ok) {
        DeleteFileW(tmpPath.c_str());
        return false;
    }

    if (!MoveFileExW(tmpPath.c_str(), dstPath.c_str(),
                     MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
        DeleteFileW(tmpPath.c_str());
        return false;
    }
    return true;
}

bool readFileAll(const std::wstring& path, std::vector<uint8_t>& outBytes) {
    outBytes.clear();
    HANDLE hFile = CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr,
                               OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (hFile == INVALID_HANDLE_VALUE) {
        return false;
    }
    LARGE_INTEGER fileSize{};
    if (!GetFileSizeEx(hFile, &fileSize) || fileSize.QuadPart < 0 ||
        fileSize.QuadPart > static_cast<LONGLONG>(512ull * 1024ull * 1024ull)) {
        CloseHandle(hFile);
        return false;
    }
    const size_t total = static_cast<size_t>(fileSize.QuadPart);
    outBytes.resize(total);
    size_t offset = 0;
    while (offset < total) {
        const DWORD chunk = static_cast<DWORD>(
            std::min<size_t>(total - offset, 64u * 1024u * 1024u));
        DWORD readBytes = 0;
        if (!ReadFile(hFile, outBytes.data() + offset, chunk, &readBytes, nullptr) ||
            readBytes == 0) {
            CloseHandle(hFile);
            outBytes.clear();
            return false;
        }
        offset += readBytes;
    }
    CloseHandle(hFile);
    return true;
}

void deleteDxbcFilesInDir(const std::wstring& dxbcDir) {
    const std::wstring pattern = joinPath(dxbcDir, L"*.dxbc");
    WIN32_FIND_DATAW fd{};
    HANDLE hFind = FindFirstFileW(pattern.c_str(), &fd);
    if (hFind == INVALID_HANDLE_VALUE) return;
    do {
        if (!(fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY)) {
            DeleteFileW(joinPath(dxbcDir, fd.cFileName).c_str());
        }
    } while (FindNextFileW(hFind, &fd));
    FindClose(hFind);
}

void deleteDirectoryRecursive(const std::wstring& dir) {
    if (dir.empty()) return;
    const std::wstring pattern = joinPath(dir, L"*");
    WIN32_FIND_DATAW fd{};
    HANDLE hFind = FindFirstFileW(pattern.c_str(), &fd);
    if (hFind != INVALID_HANDLE_VALUE) {
        do {
            if (std::wcscmp(fd.cFileName, L".") == 0 || std::wcscmp(fd.cFileName, L"..") == 0) {
                continue;
            }
            const std::wstring full = joinPath(dir, fd.cFileName);
            if (fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) {
                deleteDirectoryRecursive(full);
            } else {
                DeleteFileW(full.c_str());
            }
        } while (FindNextFileW(hFind, &fd));
        FindClose(hFind);
    }
    RemoveDirectoryW(dir.c_str());
}

std::wstring formatKeyHexW(const Key128& key) {
    wchar_t buf[33];
    swprintf_s(buf, L"%016llx%016llx",
               static_cast<unsigned long long>(key.hi),
               static_cast<unsigned long long>(key.lo));
    return buf;
}

std::wstring makeDxbcPath(const std::wstring& dxbcDir, const Key128& key) {
    return joinPath(dxbcDir, formatKeyHexW(key) + L".dxbc");
}

}  // namespace dx12mc::psocache
