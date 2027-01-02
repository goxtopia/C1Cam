#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "QNN/HTP/QnnHtpDevice.h"
#include "QNN/HTP/QnnHtpPerfInfrastructure.h"
#include "QNN/QnnInterface.h"
#include "QNN/System/QnnSystemInterface.h"

#define LOG_TAG "LyraQnnJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

using QnnInterfaceGetProvidersFn =
    Qnn_ErrorHandle_t (*)(const QnnInterface_t*** providerList, uint32_t* numProviders);
using QnnSystemInterfaceGetProvidersFn =
    Qnn_ErrorHandle_t (*)(const QnnSystemInterface_t*** providerList, uint32_t* numProviders);

void qnnLogCallback(const char* fmt, QnnLog_Level_t level, uint64_t /*timestamp*/, va_list args) {
    int prio = ANDROID_LOG_INFO;
    if (level == QNN_LOG_LEVEL_ERROR) prio = ANDROID_LOG_ERROR;
    else if (level == QNN_LOG_LEVEL_WARN) prio = ANDROID_LOG_WARN;
    else return;
    __android_log_vprint(prio, LOG_TAG, fmt, args);
}

struct TensorDesc {
    uint32_t id = 0;
    std::string name;
    Qnn_TensorType_t type = QNN_TENSOR_TYPE_UNDEFINED;
    Qnn_TensorDataFormat_t dataFormat = QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER;
    Qnn_DataType_t dataType = QNN_DATATYPE_UNDEFINED;
    Qnn_QuantizeParams_t quantizeParams = QNN_QUANTIZE_PARAMS_INIT;
    std::vector<uint32_t> dims;
    size_t elemCount = 0;
    size_t byteSize = 0;
    float scale = 1.0f;
    int32_t offset = 0;
};

size_t dataTypeByteSize(Qnn_DataType_t dt) {
    switch (dt) {
        case QNN_DATATYPE_FLOAT_32:
        case QNN_DATATYPE_INT_32:
        case QNN_DATATYPE_UINT_32:
            return 4;
        case QNN_DATATYPE_FLOAT_16:
        case QNN_DATATYPE_UFIXED_POINT_16:
        case QNN_DATATYPE_SFIXED_POINT_16:
        case QNN_DATATYPE_INT_16:
        case QNN_DATATYPE_UINT_16:
            return 2;
        case QNN_DATATYPE_UFIXED_POINT_8:
        case QNN_DATATYPE_SFIXED_POINT_8:
        case QNN_DATATYPE_INT_8:
        case QNN_DATATYPE_UINT_8:
            return 1;
        default:
            return 0;
    }
}

bool extractTensorDesc(const Qnn_Tensor_t& src, TensorDesc& dst) {
    if (src.version == QNN_TENSOR_VERSION_1) {
        const auto& t = src.v1;
        dst.id = t.id;
        dst.name = t.name ? t.name : "";
        dst.type = t.type;
        dst.dataFormat = t.dataFormat;
        dst.dataType = t.dataType;
        dst.quantizeParams = t.quantizeParams;
        dst.dims.assign(t.dimensions, t.dimensions + t.rank);
    } else if (src.version == QNN_TENSOR_VERSION_2) {
        const auto& t = src.v2;
        dst.id = t.id;
        dst.name = t.name ? t.name : "";
        dst.type = t.type;
        dst.dataFormat = t.dataFormat;
        dst.dataType = t.dataType;
        dst.quantizeParams = t.quantizeParams;
        dst.dims.assign(t.dimensions, t.dimensions + t.rank);
    } else {
        return false;
    }

    size_t elems = 1;
    for (uint32_t d : dst.dims) elems *= static_cast<size_t>(d);
    const size_t bpe = dataTypeByteSize(dst.dataType);
    if (elems == 0 || bpe == 0) return false;
    dst.elemCount = elems;
    dst.byteSize = elems * bpe;

    if (dst.quantizeParams.encodingDefinition == QNN_DEFINITION_DEFINED &&
        dst.quantizeParams.quantizationEncoding == QNN_QUANTIZATION_ENCODING_SCALE_OFFSET) {
        dst.scale = dst.quantizeParams.scaleOffsetEncoding.scale;
        dst.offset = dst.quantizeParams.scaleOffsetEncoding.offset;
    }
    return true;
}

Qnn_Tensor_t makeRuntimeTensor(const TensorDesc& desc, void* rawBuf) {
    Qnn_Tensor_t t = QNN_TENSOR_INIT;
    t.version = QNN_TENSOR_VERSION_1;
    t.v1.id = desc.id;
    t.v1.name = desc.name.c_str();
    t.v1.type = desc.type;
    t.v1.dataFormat = desc.dataFormat;
    t.v1.dataType = desc.dataType;
    t.v1.quantizeParams = desc.quantizeParams;
    t.v1.rank = static_cast<uint32_t>(desc.dims.size());
    t.v1.dimensions = const_cast<uint32_t*>(desc.dims.data());
    t.v1.memType = QNN_TENSORMEMTYPE_RAW;
    t.v1.clientBuf.data = rawBuf;
    t.v1.clientBuf.dataSize = static_cast<uint32_t>(desc.byteSize);
    return t;
}

static inline uint16_t floatToFp16(float f) {
    uint32_t x;
    std::memcpy(&x, &f, sizeof(x));
    uint32_t sign = (x >> 16) & 0x8000u;
    int32_t exp = static_cast<int32_t>((x >> 23) & 0xFFu) - 127 + 15;
    uint32_t mant = x & 0x7FFFFFu;
    if (exp <= 0) return static_cast<uint16_t>(sign);
    if (exp >= 31) return static_cast<uint16_t>(sign | 0x7BFFu);
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | (mant >> 13));
}

static inline float fp16ToFloat(uint16_t h) {
    uint32_t sign = (static_cast<uint32_t>(h) & 0x8000u) << 16;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x3FFu;
    uint32_t out;
    if (exp == 0) {
        if (mant == 0) {
            out = sign;
        } else {
            float v = static_cast<float>(mant) * (1.0f / 16777216.0f);
            return sign ? -v : v;
        }
    } else if (exp == 31) {
        out = sign | 0x7F800000u | (mant << 13);
    } else {
        out = sign | ((exp + 112u) << 23) | (mant << 13);
    }
    float res;
    std::memcpy(&res, &out, sizeof(res));
    return res;
}

bool packFloatToRaw(const TensorDesc& desc, const float* src, uint8_t* rawDst) {
    const size_t n = desc.elemCount;
    if (desc.dataType == QNN_DATATYPE_FLOAT_32) {
        std::memcpy(rawDst, src, n * sizeof(float));
        return true;
    }
    if (desc.dataType == QNN_DATATYPE_FLOAT_16) {
        auto* dst = reinterpret_cast<uint16_t*>(rawDst);
        for (size_t i = 0; i < n; ++i) dst[i] = floatToFp16(src[i]);
        return true;
    }
    if (desc.dataType == QNN_DATATYPE_UFIXED_POINT_16) {
        auto* dst = reinterpret_cast<uint16_t*>(rawDst);
        const float invScale = 1.0f / desc.scale;
        const float negOffset = -static_cast<float>(desc.offset);
        for (size_t i = 0; i < n; ++i) {
            float q = src[i] * invScale + negOffset;
            if (q <= 0.0f) dst[i] = 0u;
            else if (q >= 65535.0f) dst[i] = 65535u;
            else dst[i] = static_cast<uint16_t>(q + 0.5f);
        }
        return true;
    }
    LOGE("Unsupported input QNN dtype: 0x%x (tensor=%s)",
         static_cast<unsigned>(desc.dataType), desc.name.c_str());
    return false;
}

bool unpackRawToFloat(const TensorDesc& desc, const uint8_t* rawSrc, float* dst) {
    const size_t n = desc.elemCount;
    if (desc.dataType == QNN_DATATYPE_FLOAT_32) {
        std::memcpy(dst, rawSrc, n * sizeof(float));
        return true;
    }
    if (desc.dataType == QNN_DATATYPE_FLOAT_16) {
        const auto* src = reinterpret_cast<const uint16_t*>(rawSrc);
        for (size_t i = 0; i < n; ++i) dst[i] = fp16ToFloat(src[i]);
        return true;
    }
    if (desc.dataType == QNN_DATATYPE_UFIXED_POINT_16) {
        const auto* src = reinterpret_cast<const uint16_t*>(rawSrc);
        const float scale = desc.scale;
        const int32_t offset = desc.offset;
        for (size_t i = 0; i < n; ++i) {
            dst[i] = static_cast<float>(static_cast<int32_t>(src[i]) + offset) * scale;
        }
        return true;
    }
    LOGE("Unsupported output QNN dtype: 0x%x (tensor=%s)",
         static_cast<unsigned>(desc.dataType), desc.name.c_str());
    return false;
}

bool readFileBytes(const std::string& path, std::vector<uint8_t>& out) {
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) return false;
    const std::streamsize sz = f.tellg();
    if (sz <= 0) return false;
    out.resize(static_cast<size_t>(sz));
    f.seekg(0, std::ios::beg);
    return static_cast<bool>(f.read(reinterpret_cast<char*>(out.data()), sz));
}

struct QnnGraphRuntime {
    Qnn_ContextHandle_t contextHandle = nullptr;
    Qnn_GraphHandle_t graphHandle = nullptr;
    std::string graphName;
    std::vector<TensorDesc> inputs;
    std::vector<TensorDesc> outputs;
    std::vector<std::vector<uint8_t>> inputRawBufs;
    std::vector<std::vector<uint8_t>> outputRawBufs;
    std::vector<std::vector<float>> tmpInFloats;
    std::vector<std::vector<float>> tmpOutFloats;

    int findTensorByNameOrElems(const std::vector<TensorDesc>& list, const char* name, size_t elems) const {
        for (size_t i = 0; i < list.size(); ++i) {
            if (list[i].name == name && list[i].elemCount == elems) return static_cast<int>(i);
        }
        for (size_t i = 0; i < list.size(); ++i) {
            if (list[i].elemCount == elems) return static_cast<int>(i);
        }
        return -1;
    }
};

struct QnnDualSession {
    std::mutex execMutex;
    void* backendSo = nullptr;
    void* systemSo = nullptr;
    QNN_INTERFACE_VER_TYPE qnn = {};
    QNN_SYSTEM_INTERFACE_VER_TYPE qnnSys = {};

    Qnn_LogHandle_t logHandle = nullptr;
    Qnn_BackendHandle_t backendHandle = nullptr;
    Qnn_DeviceHandle_t deviceHandle = nullptr;

    QnnHtpDevice_PerfInfrastructure_t perfInfra = QNN_HTP_DEVICE_PERF_INFRASTRUCTURE_INIT;
    uint32_t powerConfigId = 0;
    bool hasPowerConfig = false;

    // Stream 1: GlobalSceneDiT (1x5x128x128 -> global_ctx 1x32x16x16, global_cond 1x192x1x1)
    QnnGraphRuntime globalGraph;
    int gInImgIdx = -1;
    int gOutCtxIdx = -1;
    int gOutCondIdx = -1;

    // Stream 2: LocalTileRefinerNet (rggb_sigma 1x5x528x528, global_ctx_crop 1x32x66x66, global_cond 1x192x1x1 -> binning_rgb_linear 1x3x528x528)
    QnnGraphRuntime tileGraph;
    int tInImgIdx = -1;
    int tInCtxIdx = -1;
    int tInCondIdx = -1;
    int tOutRgbIdx = -1;

    void setBurstPerformance(bool enable) {
        if (!hasPowerConfig || !perfInfra.setPowerConfig) return;

        QnnHtpPerfInfrastructure_PowerConfig_t dcvsCfg = {};
        dcvsCfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_DCVS_V3;
        dcvsCfg.dcvsV3Config.contextId = powerConfigId;
        dcvsCfg.dcvsV3Config.setDcvsEnable = 1;
        dcvsCfg.dcvsV3Config.dcvsEnable = enable ? 0 : 1;
        dcvsCfg.dcvsV3Config.powerMode = enable
            ? QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_PERFORMANCE_MODE
            : QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_POWER_SAVER_MODE;
        dcvsCfg.dcvsV3Config.setSleepLatency = 1;
        dcvsCfg.dcvsV3Config.sleepLatency = enable ? 40 : 1000;
        dcvsCfg.dcvsV3Config.setSleepDisable = 1;
        dcvsCfg.dcvsV3Config.sleepDisable = enable ? 1 : 0;
        dcvsCfg.dcvsV3Config.setBusParams = 1;
        dcvsCfg.dcvsV3Config.busVoltageCornerMin =
            enable ? DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER : DCVS_VOLTAGE_VCORNER_SVS2;
        dcvsCfg.dcvsV3Config.busVoltageCornerTarget =
            enable ? DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER : DCVS_VOLTAGE_VCORNER_SVS2;
        dcvsCfg.dcvsV3Config.busVoltageCornerMax = DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER;
        dcvsCfg.dcvsV3Config.setCoreParams = 1;
        dcvsCfg.dcvsV3Config.coreVoltageCornerMin =
            enable ? DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER : DCVS_VOLTAGE_VCORNER_SVS2;
        dcvsCfg.dcvsV3Config.coreVoltageCornerTarget =
            enable ? DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER : DCVS_VOLTAGE_VCORNER_SVS2;
        dcvsCfg.dcvsV3Config.coreVoltageCornerMax = DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER;

        QnnHtpPerfInfrastructure_PowerConfig_t rpcCfg = {};
        rpcCfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_CONTROL_LATENCY;
        rpcCfg.rpcControlLatencyConfig = enable ? 100 : 1000;

        QnnHtpPerfInfrastructure_PowerConfig_t pollCfg = {};
        pollCfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_RPC_POLLING_TIME;
        pollCfg.rpcPollingTimeConfig = enable ? QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIG_MAX_RPC_POLLING_TIME : 0;

        QnnHtpPerfInfrastructure_PowerConfig_t hmxCfg = {};
        hmxCfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_HMX_TIMEOUT_INTERVAL_US;
        hmxCfg.hmxTimeoutIntervalUsConfig = enable ? 500000 : 10000;

        const QnnHtpPerfInfrastructure_PowerConfig_t* fullCfgs[] = {
            &dcvsCfg, &rpcCfg, &pollCfg, &hmxCfg, nullptr
        };
        Qnn_ErrorHandle_t err = perfInfra.setPowerConfig(powerConfigId, fullCfgs);
        if (err != QNN_SUCCESS) {
            const QnnHtpPerfInfrastructure_PowerConfig_t* baseCfgs[] = {&dcvsCfg, &rpcCfg, nullptr};
            err = perfInfra.setPowerConfig(powerConfigId, baseCfgs);
            if (err != QNN_SUCCESS) {
                LOGW("setPowerConfig(burst=%d) returned %lu", enable ? 1 : 0, (unsigned long)err);
            }
        }
    }

    ~QnnDualSession() {
        if (hasPowerConfig && perfInfra.destroyPowerConfigId) {
            setBurstPerformance(false);
            perfInfra.destroyPowerConfigId(powerConfigId);
            hasPowerConfig = false;
        }
        if (tileGraph.contextHandle && qnn.contextFree) {
            qnn.contextFree(tileGraph.contextHandle, nullptr);
            tileGraph.contextHandle = nullptr;
        }
        if (globalGraph.contextHandle && qnn.contextFree) {
            qnn.contextFree(globalGraph.contextHandle, nullptr);
            globalGraph.contextHandle = nullptr;
        }
        if (deviceHandle && qnn.deviceFree) {
            qnn.deviceFree(deviceHandle);
            deviceHandle = nullptr;
        }
        if (backendHandle && qnn.backendFree) {
            qnn.backendFree(backendHandle);
            backendHandle = nullptr;
        }
        if (logHandle && qnn.logFree) {
            qnn.logFree(logHandle);
            logHandle = nullptr;
        }
        if (systemSo) dlclose(systemSo);
        if (backendSo) dlclose(backendSo);
    }
};

bool loadGraphFromBinary(QnnDualSession& s, const std::string& binPath, QnnGraphRuntime& g) {
    std::vector<uint8_t> binBuf;
    if (!readFileBytes(binPath, binBuf)) {
        LOGE("Failed reading context binary: %s", binPath.c_str());
        return false;
    }

    QnnSystemContext_Handle_t sysCtx = nullptr;
    if (s.qnnSys.systemContextCreate(&sysCtx) != QNN_SUCCESS || !sysCtx) {
        LOGE("systemContextCreate failed");
        return false;
    }
    const QnnSystemContext_BinaryInfo_t* binInfo = nullptr;
    Qnn_ContextBinarySize_t binInfoSize = 0;
    Qnn_ErrorHandle_t err = s.qnnSys.systemContextGetBinaryInfo(
        sysCtx,
        binBuf.data(),
        static_cast<uint64_t>(binBuf.size()),
        &binInfo,
        &binInfoSize);
    if (err != QNN_SUCCESS || !binInfo) {
        LOGE("systemContextGetBinaryInfo failed: %lu (%s)", (unsigned long)err, binPath.c_str());
        s.qnnSys.systemContextFree(sysCtx);
        return false;
    }

    uint32_t numGraphs = 0;
    const QnnSystemContext_GraphInfo_t* graphs = nullptr;
    if (binInfo->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_1) {
        numGraphs = binInfo->contextBinaryInfoV1.numGraphs;
        graphs = binInfo->contextBinaryInfoV1.graphs;
    } else if (binInfo->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2) {
        numGraphs = binInfo->contextBinaryInfoV2.numGraphs;
        graphs = binInfo->contextBinaryInfoV2.graphs;
    } else if (binInfo->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3) {
        numGraphs = binInfo->contextBinaryInfoV3.numGraphs;
        graphs = binInfo->contextBinaryInfoV3.graphs;
    }
    if (numGraphs == 0 || !graphs) {
        LOGE("No graphs found in QNN context binary: %s", binPath.c_str());
        s.qnnSys.systemContextFree(sysCtx);
        return false;
    }

    const QnnSystemContext_GraphInfo_t& g0 = graphs[0];
    const char* gName = nullptr;
    uint32_t nIn = 0, nOut = 0;
    const Qnn_Tensor_t* inT = nullptr;
    const Qnn_Tensor_t* outT = nullptr;
    if (g0.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_1) {
        gName = g0.graphInfoV1.graphName;
        nIn = g0.graphInfoV1.numGraphInputs;
        inT = g0.graphInfoV1.graphInputs;
        nOut = g0.graphInfoV1.numGraphOutputs;
        outT = g0.graphInfoV1.graphOutputs;
    } else if (g0.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2) {
        gName = g0.graphInfoV2.graphName;
        nIn = g0.graphInfoV2.numGraphInputs;
        inT = g0.graphInfoV2.graphInputs;
        nOut = g0.graphInfoV2.numGraphOutputs;
        outT = g0.graphInfoV2.graphOutputs;
    } else if (g0.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3) {
        gName = g0.graphInfoV3.graphName;
        nIn = g0.graphInfoV3.numGraphInputs;
        inT = g0.graphInfoV3.graphInputs;
        nOut = g0.graphInfoV3.numGraphOutputs;
        outT = g0.graphInfoV3.graphOutputs;
    }

    bool ok = (gName != nullptr && nIn >= 1 && nOut >= 1 && inT != nullptr && outT != nullptr);
    if (ok) {
        g.graphName = gName;
        g.inputs.resize(nIn);
        g.outputs.resize(nOut);
        for (uint32_t i = 0; i < nIn && ok; ++i) ok = extractTensorDesc(inT[i], g.inputs[i]);
        for (uint32_t i = 0; i < nOut && ok; ++i) ok = extractTensorDesc(outT[i], g.outputs[i]);
    }
    s.qnnSys.systemContextFree(sysCtx);
    if (!ok) {
        LOGE("Failed parsing graph tensor descriptors from %s", binPath.c_str());
        return false;
    }

    err = s.qnn.contextCreateFromBinary(
        s.backendHandle,
        s.deviceHandle,
        nullptr,
        binBuf.data(),
        static_cast<Qnn_ContextBinarySize_t>(binBuf.size()),
        &g.contextHandle,
        nullptr);
    if (err != QNN_SUCCESS || !g.contextHandle) {
        LOGE("QnnContext_createFromBinary failed: %lu (bin=%s)", (unsigned long)err, binPath.c_str());
        return false;
    }

    err = s.qnn.graphRetrieve(g.contextHandle, g.graphName.c_str(), &g.graphHandle);
    if (err != QNN_SUCCESS || !g.graphHandle) {
        LOGE("QnnGraph_retrieve(%s) failed: %lu", g.graphName.c_str(), (unsigned long)err);
        return false;
    }

    g.inputRawBufs.resize(g.inputs.size());
    g.tmpInFloats.resize(g.inputs.size());
    for (size_t i = 0; i < g.inputs.size(); ++i) {
        g.inputRawBufs[i].resize(g.inputs[i].byteSize);
        g.tmpInFloats[i].resize(g.inputs[i].elemCount);
    }
    g.outputRawBufs.resize(g.outputs.size());
    g.tmpOutFloats.resize(g.outputs.size());
    for (size_t i = 0; i < g.outputs.size(); ++i) {
        g.outputRawBufs[i].resize(g.outputs[i].byteSize);
        g.tmpOutFloats[i].resize(g.outputs[i].elemCount);
    }

    LOGI("Loaded QNN HTP graph=%s (inputs=%zu outputs=%zu)",
         g.graphName.c_str(), g.inputs.size(), g.outputs.size());
    return true;
}

bool executeGraph(QnnDualSession& s, QnnGraphRuntime& g) {
    std::vector<Qnn_Tensor_t> inTensors;
    inTensors.reserve(g.inputs.size());
    for (size_t i = 0; i < g.inputs.size(); ++i) {
        if (!packFloatToRaw(g.inputs[i], g.tmpInFloats[i].data(), g.inputRawBufs[i].data())) {
            return false;
        }
        inTensors.push_back(makeRuntimeTensor(g.inputs[i], g.inputRawBufs[i].data()));
    }

    std::vector<Qnn_Tensor_t> outTensors;
    outTensors.reserve(g.outputs.size());
    for (size_t i = 0; i < g.outputs.size(); ++i) {
        outTensors.push_back(makeRuntimeTensor(g.outputs[i], g.outputRawBufs[i].data()));
    }

    Qnn_ErrorHandle_t err = s.qnn.graphExecute(
        g.graphHandle,
        inTensors.data(),
        static_cast<uint32_t>(inTensors.size()),
        outTensors.data(),
        static_cast<uint32_t>(outTensors.size()),
        nullptr,
        nullptr);
    if (err != QNN_SUCCESS) {
        LOGE("QnnGraph_execute(%s) failed: %lu", g.graphName.c_str(), (unsigned long)err);
        return false;
    }

    for (size_t i = 0; i < g.outputs.size(); ++i) {
        if (!unpackRawToFloat(g.outputs[i], g.outputRawBufs[i].data(), g.tmpOutFloats[i].data())) {
            return false;
        }
    }
    return true;
}

std::string jstringToStd(JNIEnv* env, jstring js) {
    if (!js) return "";
    const char* c = env->GetStringUTFChars(js, nullptr);
    std::string out(c ? c : "");
    if (c) env->ReleaseStringUTFChars(js, c);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_zhuo_c1cam_processing_LyraQnnNative_nativeCreateDual(
    JNIEnv* env,
    jclass /*clazz*/,
    jstring jHtpSoPath,
    jstring jSystemSoPath,
    jstring jGlobalBinPath,
    jstring jTileBinPath) {

    const std::string htpPath = jstringToStd(env, jHtpSoPath);
    const std::string sysPath = jstringToStd(env, jSystemSoPath);
    const std::string globalBinPath = jstringToStd(env, jGlobalBinPath);
    const std::string tileBinPath = jstringToStd(env, jTileBinPath);

    auto s = std::make_unique<QnnDualSession>();

    s->backendSo = dlopen(htpPath.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!s->backendSo) {
        LOGE("dlopen(%s) failed: %s", htpPath.c_str(), dlerror());
        return 0;
    }
    s->systemSo = dlopen(sysPath.c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!s->systemSo) {
        LOGE("dlopen(%s) failed: %s", sysPath.c_str(), dlerror());
        return 0;
    }

    auto getProviders = reinterpret_cast<QnnInterfaceGetProvidersFn>(
        dlsym(s->backendSo, "QnnInterface_getProviders"));
    auto getSysProviders = reinterpret_cast<QnnSystemInterfaceGetProvidersFn>(
        dlsym(s->systemSo, "QnnSystemInterface_getProviders"));
    if (!getProviders || !getSysProviders) {
        LOGE("Missing QNN provider entry points");
        return 0;
    }

    const QnnInterface_t** providers = nullptr;
    uint32_t numProviders = 0;
    if (getProviders(&providers, &numProviders) != QNN_SUCCESS || !providers || numProviders == 0) {
        LOGE("QnnInterface_getProviders failed");
        return 0;
    }
    const QnnInterface_t* chosen = nullptr;
    for (uint32_t i = 0; i < numProviders; ++i) {
        if (providers[i] &&
            providers[i]->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR &&
            providers[i]->apiVersion.coreApiVersion.minor <= QNN_API_VERSION_MINOR) {
            chosen = providers[i];
            break;
        }
    }
    if (!chosen) chosen = providers[0];
    s->qnn = chosen->QNN_INTERFACE_VER_NAME;

    const QnnSystemInterface_t** sysProviders = nullptr;
    uint32_t numSysProviders = 0;
    if (getSysProviders(&sysProviders, &numSysProviders) != QNN_SUCCESS || !sysProviders || numSysProviders == 0) {
        LOGE("QnnSystemInterface_getProviders failed");
        return 0;
    }
    s->qnnSys = sysProviders[0]->QNN_SYSTEM_INTERFACE_VER_NAME;

    if (s->qnn.logCreate) {
        s->qnn.logCreate(qnnLogCallback, QNN_LOG_LEVEL_WARN, &s->logHandle);
    }

    Qnn_ErrorHandle_t err = s->qnn.backendCreate(s->logHandle, nullptr, &s->backendHandle);
    if (err != QNN_SUCCESS || !s->backendHandle) {
        LOGE("QnnBackend_create failed: %lu", (unsigned long)err);
        return 0;
    }

    if (s->qnn.deviceCreate) {
        err = s->qnn.deviceCreate(s->logHandle, nullptr, &s->deviceHandle);
        if (err != QNN_SUCCESS && err != QNN_DEVICE_ERROR_UNSUPPORTED_FEATURE) {
            LOGE("QnnDevice_create failed: %lu", (unsigned long)err);
            return 0;
        }
    }

    if (s->qnn.deviceGetInfrastructure) {
        QnnDevice_Infrastructure_t infraPtr = nullptr;
        if (s->qnn.deviceGetInfrastructure(&infraPtr) == QNN_SUCCESS && infraPtr) {
            auto* htpInfra = reinterpret_cast<QnnHtpDevice_Infrastructure_t*>(infraPtr);
            if (htpInfra->infraType == QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF) {
                s->perfInfra = htpInfra->perfInfra;
                if (s->perfInfra.createPowerConfigId &&
                    s->perfInfra.createPowerConfigId(0, 0, &s->powerConfigId) == QNN_SUCCESS) {
                    s->hasPowerConfig = true;
                }
            }
        }
    }

    if (!loadGraphFromBinary(*s, globalBinPath, s->globalGraph)) return 0;
    if (!loadGraphFromBinary(*s, tileBinPath, s->tileGraph)) return 0;

    // Bind tensor slots strictly by name + element count
    s->gInImgIdx = s->globalGraph.findTensorByNameOrElems(s->globalGraph.inputs, "global_rggb_sigma", 5 * 128 * 128);
    s->gOutCtxIdx = s->globalGraph.findTensorByNameOrElems(s->globalGraph.outputs, "global_ctx", 32 * 16 * 16);
    s->gOutCondIdx = s->globalGraph.findTensorByNameOrElems(s->globalGraph.outputs, "global_cond", 192);

    s->tInImgIdx = s->tileGraph.findTensorByNameOrElems(s->tileGraph.inputs, "rggb_sigma", 5 * 528 * 528);
    s->tInCtxIdx = s->tileGraph.findTensorByNameOrElems(s->tileGraph.inputs, "global_ctx_crop", 32 * 66 * 66);
    s->tInCondIdx = s->tileGraph.findTensorByNameOrElems(s->tileGraph.inputs, "global_cond", 192);
    s->tOutRgbIdx = s->tileGraph.findTensorByNameOrElems(s->tileGraph.outputs, "binning_rgb_linear", 3 * 528 * 528);

    if (s->gInImgIdx < 0 || s->gOutCtxIdx < 0 || s->gOutCondIdx < 0 ||
        s->tInImgIdx < 0 || s->tInCtxIdx < 0 || s->tInCondIdx < 0 || s->tOutRgbIdx < 0) {
        LOGE("Tensor binding mismatch: g(%d,%d,%d) t(%d,%d,%d,%d)",
             s->gInImgIdx, s->gOutCtxIdx, s->gOutCondIdx,
             s->tInImgIdx, s->tInCtxIdx, s->tInCondIdx, s->tOutRgbIdx);
        return 0;
    }

    LOGI("Dual-Stream Lyra v4 QNN session ready (shared HTP backend/device/burst)");
    return reinterpret_cast<jlong>(s.release());
}

JNIEXPORT void JNICALL
Java_com_zhuo_c1cam_processing_LyraQnnNative_nativeSetBurst(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle,
    jboolean enable) {
    if (!handle) return;
    auto* s = reinterpret_cast<QnnDualSession*>(handle);
    std::lock_guard<std::mutex> lock(s->execMutex);
    s->setBurstPerformance(enable == JNI_TRUE);
}

JNIEXPORT jboolean JNICALL
Java_com_zhuo_c1cam_processing_LyraQnnNative_nativeRunGlobal(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jfloatArray jGlobalInChw,
    jfloatArray jOutCtxChw,
    jfloatArray jOutCond) {
    if (!handle || !jGlobalInChw || !jOutCtxChw || !jOutCond) return JNI_FALSE;
    auto* s = reinterpret_cast<QnnDualSession*>(handle);
    std::lock_guard<std::mutex> lock(s->execMutex);

    auto& g = s->globalGraph;
    const jsize inLen = env->GetArrayLength(jGlobalInChw);
    const jsize ctxLen = env->GetArrayLength(jOutCtxChw);
    const jsize condLen = env->GetArrayLength(jOutCond);
    if (static_cast<size_t>(inLen) != g.inputs[s->gInImgIdx].elemCount ||
        static_cast<size_t>(ctxLen) != g.outputs[s->gOutCtxIdx].elemCount ||
        static_cast<size_t>(condLen) != g.outputs[s->gOutCondIdx].elemCount) {
        LOGE("Global tensor size mismatch");
        return JNI_FALSE;
    }

    env->GetFloatArrayRegion(jGlobalInChw, 0, inLen, g.tmpInFloats[s->gInImgIdx].data());
    if (env->ExceptionCheck()) return JNI_FALSE;

    if (!executeGraph(*s, g)) return JNI_FALSE;

    env->SetFloatArrayRegion(jOutCtxChw, 0, ctxLen, g.tmpOutFloats[s->gOutCtxIdx].data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    env->SetFloatArrayRegion(jOutCond, 0, condLen, g.tmpOutFloats[s->gOutCondIdx].data());
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_zhuo_c1cam_processing_LyraQnnNative_nativeRunTileDual(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong handle,
    jfloatArray jTileInChw,
    jfloatArray jCtxCropChw,
    jfloatArray jGlobalCond,
    jfloatArray jOutputRgbChw) {
    if (!handle || !jTileInChw || !jCtxCropChw || !jGlobalCond || !jOutputRgbChw) return JNI_FALSE;
    auto* s = reinterpret_cast<QnnDualSession*>(handle);
    std::lock_guard<std::mutex> lock(s->execMutex);

    auto& t = s->tileGraph;
    const jsize imgLen = env->GetArrayLength(jTileInChw);
    const jsize ctxLen = env->GetArrayLength(jCtxCropChw);
    const jsize condLen = env->GetArrayLength(jGlobalCond);
    const jsize outLen = env->GetArrayLength(jOutputRgbChw);
    if (static_cast<size_t>(imgLen) != t.inputs[s->tInImgIdx].elemCount ||
        static_cast<size_t>(ctxLen) != t.inputs[s->tInCtxIdx].elemCount ||
        static_cast<size_t>(condLen) != t.inputs[s->tInCondIdx].elemCount ||
        static_cast<size_t>(outLen) != t.outputs[s->tOutRgbIdx].elemCount) {
        LOGE("Tile dual tensor size mismatch");
        return JNI_FALSE;
    }

    env->GetFloatArrayRegion(jTileInChw, 0, imgLen, t.tmpInFloats[s->tInImgIdx].data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    env->GetFloatArrayRegion(jCtxCropChw, 0, ctxLen, t.tmpInFloats[s->tInCtxIdx].data());
    if (env->ExceptionCheck()) return JNI_FALSE;
    env->GetFloatArrayRegion(jGlobalCond, 0, condLen, t.tmpInFloats[s->tInCondIdx].data());
    if (env->ExceptionCheck()) return JNI_FALSE;

    if (!executeGraph(*s, t)) return JNI_FALSE;

    env->SetFloatArrayRegion(jOutputRgbChw, 0, outLen, t.tmpOutFloats[s->tOutRgbIdx].data());
    return env->ExceptionCheck() ? JNI_FALSE : JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_zhuo_c1cam_processing_LyraQnnNative_nativeDestroy(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jlong handle) {
    if (!handle) return;
    auto* s = reinterpret_cast<QnnDualSession*>(handle);
    delete s;
}

} // extern "C"
