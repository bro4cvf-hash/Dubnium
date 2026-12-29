#include "dx12_device_internal.h"

#include <dxcapi.h>

#include <algorithm>
#include <mutex>

namespace dx12mc::dev {

namespace {

using DxcCreateInstanceFn = HRESULT(WINAPI*)(REFCLSID, REFIID, LPVOID*);

struct DxcRuntime {
    bool attempted = false;
    HMODULE dxilLib = nullptr;
    HMODULE dxcLib = nullptr;
    DxcCreateInstanceFn createInstance = nullptr;
    std::mutex mu;
};

DxcRuntime& dxcRuntime() {
    static DxcRuntime rt;
    return rt;
}

std::wstring findSdkDxcompilerDir() {
    wchar_t pf86[MAX_PATH]{};
    DWORD n = GetEnvironmentVariableW(L"ProgramFiles(x86)", pf86, MAX_PATH);
    if (n == 0 || n >= MAX_PATH) return {};
    std::wstring binRoot = std::wstring(pf86) + L"\\Windows Kits\\10\\bin\\";
    WIN32_FIND_DATAW fd{};
    HANDLE h = FindFirstFileW((binRoot + L"10.0.*").c_str(), &fd);
    if (h == INVALID_HANDLE_VALUE) return {};
    std::vector<std::wstring> versions;
    do {
        if ((fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0) {
            std::wstring candidate = binRoot + fd.cFileName + L"\\x64";
            if (GetFileAttributesW((candidate + L"\\dxcompiler.dll").c_str()) != INVALID_FILE_ATTRIBUTES) {
                versions.push_back(candidate);
            }
        }
    } while (FindNextFileW(h, &fd));
    FindClose(h);
    if (versions.empty()) return {};
    std::sort(versions.begin(), versions.end(), std::greater<>());
    return versions.front();
}

bool ensureDxcLoaded() {
    DxcRuntime& rt = dxcRuntime();
    std::lock_guard<std::mutex> lk(rt.mu);
    if (rt.attempted) return rt.createInstance != nullptr;
    rt.attempted = true;

    rt.dxilLib = LoadLibraryW(L"dxil.dll");
    rt.dxcLib = LoadLibraryW(L"dxcompiler.dll");
    if (!rt.dxcLib) {
        std::wstring sdkDir = findSdkDxcompilerDir();
        if (!sdkDir.empty()) {
            if (!rt.dxilLib) {
                rt.dxilLib = LoadLibraryW((sdkDir + L"\\dxil.dll").c_str());
            }
            rt.dxcLib = LoadLibraryW((sdkDir + L"\\dxcompiler.dll").c_str());
            if (rt.dxcLib) {
                dbgLogInfo("dxc: loaded dxcompiler.dll from %ls", sdkDir.c_str());
            }
        }
    }
    if (!rt.dxcLib) {
        dbgLogInfo("dxc: dxcompiler.dll unavailable; SM 6.0 fallback disabled");
        return false;
    }
    rt.createInstance = reinterpret_cast<DxcCreateInstanceFn>(
        GetProcAddress(rt.dxcLib, "DxcCreateInstance"));
    return rt.createInstance != nullptr;
}

}  // namespace

bool compileShaderDxil(const std::vector<uint8_t>& src, const char* stageName,
    const wchar_t* target, std::vector<uint8_t>& outDxil, std::string& err) {
    outDxil.clear();
    if (src.empty() || !target) return false;
    if (!ensureDxcLoaded()) {
        err = "dxcompiler.dll not found";
        return false;
    }
    DxcCreateInstanceFn createFn = dxcRuntime().createInstance;
    ComPtr<IDxcUtils> utils;
    ComPtr<IDxcCompiler3> compiler;
    if (FAILED(createFn(CLSID_DxcUtils, IID_PPV_ARGS(&utils))) || !utils) {
        err = "DxcCreateInstance(CLSID_DxcUtils) failed";
        return false;
    }
    if (FAILED(createFn(CLSID_DxcCompiler, IID_PPV_ARGS(&compiler))) || !compiler) {
        err = "DxcCreateInstance(CLSID_DxcCompiler) failed";
        return false;
    }
    DxcBuffer buf{};
    buf.Ptr = src.data();
    buf.Size = src.size();
    buf.Encoding = DXC_CP_UTF8;
    const wchar_t* args[] = { L"-E", L"main", L"-T", target, L"-O3" };
    ComPtr<IDxcResult> result;
    HRESULT hr = compiler->Compile(&buf, args, static_cast<UINT32>(std::size(args)),
        nullptr, IID_PPV_ARGS(&result));
    if (FAILED(hr) || !result) {
        err = "IDxcCompiler3::Compile failed hr=0x" + hrText(hr);
        return false;
    }
    HRESULT status = E_FAIL;
    result->GetStatus(&status);
    if (FAILED(status)) {
        ComPtr<IDxcBlobUtf8> errors;
        if (SUCCEEDED(result->GetOutput(DXC_OUT_ERRORS, IID_PPV_ARGS(&errors), nullptr)) && errors) {
            err.assign(errors->GetStringPointer(), errors->GetStringLength());
        } else {
            err = "DXC compile failed status=0x" + hrText(status);
        }
        dbgLog("DXC COMPILE FAIL %s (%ls): %s",
            stageName ? stageName : "?", target, err.c_str());
        return false;
    }
    ComPtr<IDxcBlob> obj;
    if (FAILED(result->GetOutput(DXC_OUT_OBJECT, IID_PPV_ARGS(&obj), nullptr)) || !obj
        || obj->GetBufferSize() == 0) {
        err = "DXC produced empty object blob";
        return false;
    }
    const uint8_t* ptr = static_cast<const uint8_t*>(obj->GetBufferPointer());
    outDxil.assign(ptr, ptr + obj->GetBufferSize());
    return true;
}

}  // namespace dx12mc::dev
