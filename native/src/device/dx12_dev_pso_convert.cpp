#include "dx12_device_internal.h"

namespace dx12mc::dev {

// ---------------------------------------------------------------------------
// P4: 图形管线（D3DCompile + root signature + 双 PSO）
// ---------------------------------------------------------------------------

// MC BlendFactor ordinal -> D3D12_BLEND（枚举声明顺序）
D3D12_BLEND toD3d12BlendFactor(uint8_t f) {
    switch (f) {
        case 0: return D3D12_BLEND_BLEND_FACTOR;      // CONSTANT_ALPHA
        case 1: return D3D12_BLEND_BLEND_FACTOR;      // CONSTANT_COLOR
        case 2: return D3D12_BLEND_DEST_ALPHA;        // DST_ALPHA
        case 3: return D3D12_BLEND_DEST_COLOR;        // DST_COLOR
        case 4: return D3D12_BLEND_ONE;               // ONE
        case 5: return D3D12_BLEND_INV_BLEND_FACTOR;  // ONE_MINUS_CONSTANT_ALPHA
        case 6: return D3D12_BLEND_INV_BLEND_FACTOR;  // ONE_MINUS_CONSTANT_COLOR
        case 7: return D3D12_BLEND_INV_DEST_ALPHA;    // ONE_MINUS_DST_ALPHA
        case 8: return D3D12_BLEND_INV_DEST_COLOR;    // ONE_MINUS_DST_COLOR
        case 9: return D3D12_BLEND_INV_SRC_ALPHA;     // ONE_MINUS_SRC_ALPHA
        case 10: return D3D12_BLEND_INV_SRC_COLOR;    // ONE_MINUS_SRC_COLOR
        case 11: return D3D12_BLEND_SRC_ALPHA;        // SRC_ALPHA
        case 12: return D3D12_BLEND_SRC_ALPHA_SAT;    // SRC_ALPHA_SATURATE
        case 13: return D3D12_BLEND_SRC_COLOR;        // SRC_COLOR
        case 14: return D3D12_BLEND_ZERO;             // ZERO
        default: return D3D12_BLEND_ONE;
    }
}

// MC BlendOp ordinal -> D3D12_BLEND_OP
D3D12_BLEND_OP toD3d12BlendOp(uint8_t op) {
    switch (op) {
        case 0: return D3D12_BLEND_OP_ADD;            // ADD
        case 1: return D3D12_BLEND_OP_SUBTRACT;       // SUBTRACT
        case 2: return D3D12_BLEND_OP_REV_SUBTRACT;   // REVERSE_SUBTRACT
        case 3: return D3D12_BLEND_OP_MIN;            // MIN
        case 4: return D3D12_BLEND_OP_MAX;            // MAX
        default: return D3D12_BLEND_OP_ADD;
    }
}

// MC CompareOp ordinal -> D3D12_COMPARISON_FUNC
D3D12_COMPARISON_FUNC toD3d12Compare(uint8_t c) {
    switch (c) {
        case 0: return D3D12_COMPARISON_FUNC_ALWAYS;         // ALWAYS_PASS
        case 1: return D3D12_COMPARISON_FUNC_LESS;           // LESS_THAN
        case 2: return D3D12_COMPARISON_FUNC_LESS_EQUAL;     // LESS_THAN_OR_EQUAL
        case 3: return D3D12_COMPARISON_FUNC_EQUAL;          // EQUAL
        case 4: return D3D12_COMPARISON_FUNC_NOT_EQUAL;      // NOT_EQUAL
        case 5: return D3D12_COMPARISON_FUNC_GREATER_EQUAL;  // GREATER_THAN_OR_EQUAL
        case 6: return D3D12_COMPARISON_FUNC_GREATER;        // GREATER_THAN
        case 7: return D3D12_COMPARISON_FUNC_NEVER;          // NEVER_PASS
        default: return D3D12_COMPARISON_FUNC_ALWAYS;
    }
}

// MC PrimitiveTopology ordinal -> D3D12_PRIMITIVE_TOPOLOGY_TYPE
D3D12_PRIMITIVE_TOPOLOGY_TYPE toTopologyType(int t) {
    switch (t) {
        // MC 26.2 PrimitiveTopology.LINES (0) is quad-expanded into triangles by rendertype_lines.vsh.
        case 1: case 2: return D3D12_PRIMITIVE_TOPOLOGY_TYPE_LINE;           // DEBUG_LINES/DEBUG_LINE_STRIP
        case 3: return D3D12_PRIMITIVE_TOPOLOGY_TYPE_POINT;                  // POINTS
        default: return D3D12_PRIMITIVE_TOPOLOGY_TYPE_TRIANGLE;              // LINES/TRIANGLES/STRIP/FAN/QUADS
    }
}

// MC PrimitiveTopology ordinal -> 命令列表级 D3D_PRIMITIVE_TOPOLOGY。
// D3D12 命令列表初始 topology 是 UNDEFINED，任何 draw 前必须 IASetPrimitiveTopology，
// 否则 GPU 丢弃全部图元（纯 clear 色黑屏根因）。QUADS 无原生支持，回退 TRIANGLELIST。
D3D12_PRIMITIVE_TOPOLOGY toPrimitiveTopology(int t) {
    switch (t) {
        // MC 26.2 PrimitiveTopology.LINES (0) emits 6 indices/quad (TRIANGLES), not hardware lines.
        case 1: return D3D_PRIMITIVE_TOPOLOGY_LINELIST;             // DEBUG_LINES
        case 2: return D3D_PRIMITIVE_TOPOLOGY_LINESTRIP;            // DEBUG_LINE_STRIP
        case 3: return D3D_PRIMITIVE_TOPOLOGY_POINTLIST;            // POINTS
        case 5: return D3D_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP;        // TRIANGLE_STRIP
        case 6: return D3D_PRIMITIVE_TOPOLOGY_TRIANGLEFAN;          // TRIANGLE_FAN
        case 7: return D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST;         // QUADS（不支持，回退）
        default: return D3D_PRIMITIVE_TOPOLOGY_TRIANGLELIST;        // LINES/TRIANGLES 等
    }
}

static std::string rewriteSampleToSampleLevel0(const std::string& hlsl) {
    const std::string needle = ".Sample(";
    std::string out;
    out.reserve(hlsl.size() + 128);
    size_t pos = 0;
    while (pos < hlsl.size()) {
        size_t hit = hlsl.find(needle, pos);
        if (hit == std::string::npos) {
            out.append(hlsl, pos, std::string::npos);
            break;
        }
        out.append(hlsl, pos, hit - pos);
        out.append(".SampleLevel(");
        size_t i = hit + needle.size();
        int depth = 1;
        while (i < hlsl.size() && depth > 0) {
            char c = hlsl[i];
            if (c == '(') ++depth;
            else if (c == ')') --depth;
            if (depth == 0) {
                out.append(", 0.0f)");
                ++i;
                break;
            }
            out.push_back(c);
            ++i;
        }
        pos = i;
    }
    return out;
}

bool compileShaderBytecode(const std::vector<uint8_t>& src, const char* stageName,
    const char* target, ComPtr<ID3DBlob>& out, std::string& err) {
    static const UINT sCompileFlags = []() {
        const char* dbg = std::getenv("DX12_SHADER_DEBUG");
        if (dbg && dbg[0] == '1') {
            return (UINT)(D3DCOMPILE_DEBUG | D3DCOMPILE_SKIP_OPTIMIZATION);
        }
        return (UINT)D3DCOMPILE_OPTIMIZATION_LEVEL3;
    }();
    ComPtr<ID3DBlob> errBlob;
    HRESULT hr = psocache::compileShaderCached(
        reinterpret_cast<const char*>(src.data()), src.size(), stageName, nullptr, nullptr,
        "main", target, sCompileFlags, 0, &out, &errBlob);
    if (FAILED(hr) && target && std::strcmp(target, "ps_5_1") == 0) {
        std::string firstMsg;
        if (errBlob && errBlob->GetBufferSize() > 0) {
            firstMsg.assign(static_cast<const char*>(errBlob->GetBufferPointer()),
                errBlob->GetBufferSize());
        }
        // FXC ps_5_1 rejects implicit-gradient .Sample() inside varying-iteration loops (X3570 + X3511).
        if (firstMsg.find("X3570") != std::string::npos && firstMsg.find("X3511") != std::string::npos) {
            std::string patched = rewriteSampleToSampleLevel0(
                std::string(reinterpret_cast<const char*>(src.data()), src.size()));
            ComPtr<ID3DBlob> retryErr;
            HRESULT retryHr = psocache::compileShaderCached(
                patched.data(), patched.size(), stageName, nullptr, nullptr,
                "main", target, sCompileFlags, 0, &out, &retryErr);
            if (SUCCEEDED(retryHr)) {
                dbgLog("compileShaderBytecode: %s (%s) succeeded via SampleLevel(0) fallback for X3570/X3511",
                    stageName ? stageName : "?", target);
                return true;
            }
            if (retryErr && retryErr->GetBufferSize() > 0) {
                errBlob = std::move(retryErr);
                hr = retryHr;
            }
        }
    }
    if (FAILED(hr)) {
        std::string msg;
        if (errBlob && errBlob->GetBufferSize() > 0) {
            const char* m = static_cast<const char*>(errBlob->GetBufferPointer());
            msg.assign(m, errBlob->GetBufferSize());
        }
        err = std::string("D3DCompile(") + target + ") hr=0x" + hrText(hr)
            + (msg.empty() ? "" : "\n" + msg);
        dbgLog("COMPILE FAIL %s (%s): hr=0x%s\n%s",
            stageName ? stageName : "?", target ? target : "?",
            hrText(hr).c_str(), msg.c_str());
        if (const char* lp = std::strchr(msg.c_str(), '(')) {
            int errLine = std::atoi(lp + 1);
            if (errLine > 0) {
                std::string s(reinterpret_cast<const char*>(src.data()), src.size());
                int cur = 1, lo = errLine - 10, hi = errLine + 12;
                size_t p = 0;
                while (p < s.size() && cur <= hi) {
                    size_t nl = s.find('\n', p);
                    if (nl == std::string::npos) nl = s.size();
                    if (cur >= lo) dbgLog("  %4d: %.*s", cur, (int)(nl - p), s.data() + p);
                    p = nl + 1;
                    ++cur;
                }
            }
        }
        return false;
    }
    return true;
}

}  // namespace dx12mc::dev
