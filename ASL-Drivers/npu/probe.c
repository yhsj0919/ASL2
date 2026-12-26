/*
 * Android application-UID interoperability trial. No application or vendor
 * binaries are bundled. Only this measured ABI may run the XNN exercise.
 */
#include <android/NeuralNetworks.h>
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

#define REPORT(...) __android_log_print(ANDROID_LOG_INFO,"NGNpuQA",__VA_ARGS__)
#define NN_STEP(expr) do { status=(expr); if(status!=ANEURALNETWORKS_NO_ERROR) { \
    REPORT("NNAPI %s failed=%d",#expr,status); goto out; } } while(0)

static void add_test(const ANeuralNetworksDevice *device) {
    ANeuralNetworksModel *model=NULL;
    ANeuralNetworksCompilation *compilation=NULL;
    ANeuralNetworksExecution *execution=NULL;
    const uint32_t dims[]={1,4}, in[]={0,1}, operands[]={0,1,2}, out[]={3};
    const ANeuralNetworksOperandType tensor={.type=ANEURALNETWORKS_TENSOR_FLOAT32,
            .dimensionCount=2,.dimensions=dims};
    const ANeuralNetworksOperandType scalar={.type=ANEURALNETWORKS_INT32};
    int32_t activation=ANEURALNETWORKS_FUSED_NONE;
    const float a[]={1,-4,3,7}, b[]={2,2,4,1}, expected[]={3,-2,7,8};
    float actual[4]={0};
    bool supported=false;
    int status;
    NN_STEP(ANeuralNetworksModel_create(&model));
    NN_STEP(ANeuralNetworksModel_addOperand(model,&tensor));
    NN_STEP(ANeuralNetworksModel_addOperand(model,&tensor));
    NN_STEP(ANeuralNetworksModel_addOperand(model,&scalar));
    NN_STEP(ANeuralNetworksModel_setOperandValue(model,2,&activation,sizeof(activation)));
    NN_STEP(ANeuralNetworksModel_addOperand(model,&tensor));
    NN_STEP(ANeuralNetworksModel_addOperation(model,ANEURALNETWORKS_ADD,3,operands,1,out));
    NN_STEP(ANeuralNetworksModel_identifyInputsAndOutputs(model,2,in,1,out));
    NN_STEP(ANeuralNetworksModel_finish(model));
    NN_STEP(ANeuralNetworksModel_getSupportedOperationsForDevices(model,&device,1,&supported));
    if (!supported) { REPORT("NNAPI ADD unsupported"); goto out; }
    // One named target only. No automatic CPU fallback.
    NN_STEP(ANeuralNetworksCompilation_createForDevices(model,&device,1,&compilation));
    NN_STEP(ANeuralNetworksCompilation_finish(compilation));
    NN_STEP(ANeuralNetworksExecution_create(compilation,&execution));
    NN_STEP(ANeuralNetworksExecution_setInput(execution,0,NULL,a,sizeof(a)));
    NN_STEP(ANeuralNetworksExecution_setInput(execution,1,NULL,b,sizeof(b)));
    NN_STEP(ANeuralNetworksExecution_setOutput(execution,0,NULL,actual,sizeof(actual)));
    NN_STEP(ANeuralNetworksExecution_compute(execution));
    REPORT("NNAPI ADD exact=%d",memcmp(actual,expected,sizeof(actual))==0);
out:
    ANeuralNetworksExecution_free(execution);
    ANeuralNetworksCompilation_free(compilation);
    ANeuralNetworksModel_free(model);
}

static void nnapi(void) {
    uint32_t count=0;
    int status=ANeuralNetworks_getDeviceCount(&count);
    REPORT("NNAPI status=%d count=%u",status,count);
    if(status) return;
    for (uint32_t i=0;i<count;i++) {
        ANeuralNetworksDevice *device=NULL;
        const char *name="?", *version="?";
        int32_t type=-1;
        if(ANeuralNetworks_getDevice(i,&device)!=0 || !device) continue;
        ANeuralNetworksDevice_getName(device,&name);
        ANeuralNetworksDevice_getVersion(device,&version);
        ANeuralNetworksDevice_getType(device,&type);
        REPORT("NNAPI device=%s version=%s type=%d",name,version,type);
        if (type==ANEURALNETWORKS_DEVICE_ACCELERATOR || type==ANEURALNETWORKS_DEVICE_CPU)
            add_test(device);
    }
}

typedef void *Handle;
typedef void (*Logger)(int,const char *);
typedef const char *(*Version)(void);
typedef Handle (*CreateLoggerFn)(Logger);
typedef Handle (*CreateDeviceFn)(const void *,Handle);
typedef Handle (*CreateRuntimeFn)(Handle,Handle,const char *);
typedef Handle (*CreateStream)(Handle);
typedef int (*Sync)(Handle);
typedef void (*Destroy)(Handle);
typedef int (*Allocate)(Handle,void **,long);
typedef int (*Transfer)(Handle,void *,const void *,long);
typedef int (*Release)(Handle,void *);
static void vendor_log(int level,const char *line) {
    if(level<=2 && line) REPORT("XNN level=%d %.180s",level,line);
}

#define RESOLVE(type,name) type name=(type)dlsym(lib,"Xnn_" #name); \
    if(!name){ REPORT("XNN missing " #name); return; }

static void xnn(void *lib) {
    RESOLVE(Version,GetSdkVersion)
    const char *version=GetSdkVersion();
    REPORT("XNN SDK=%s",version?version:"unknown");
    if (!version || strcmp(version,"2.1.7")) return;
    RESOLVE(CreateLoggerFn,CreateLogger)
    RESOLVE(Destroy,DestroyLogger)
    RESOLVE(CreateDeviceFn,CreateDevice)
    RESOLVE(Destroy,DestroyDevice)
    RESOLVE(Allocate,DeviceMalloc)
    RESOLVE(Release,DeviceFree)
    RESOLVE(Transfer,MemcpyFromDdrToDmaBuf)
    RESOLVE(Transfer,MemcpyFromDmaBufToDdr)
    RESOLVE(CreateRuntimeFn,CreateRuntime)
    RESOLVE(Destroy,DestroyRuntime)
    RESOLVE(CreateStream,RuntimeCreateStream)
    RESOLVE(Destroy,RuntimeDestroyStream)
    RESOLVE(Sync,StreamSynchronizeV2)
    // The matched ARM64 wrapper consumes device index 0 at byte offset 8.
    _Alignas(16) const uint32_t config[16]={0};
    Handle logger=CreateLogger(vendor_log);
    if(!logger){REPORT("XNN logger unavailable");return;}
    Handle device=CreateDevice(config,logger);
    REPORT("XNN device=%d",device!=NULL);
    if(device) {
        Handle runtime=CreateRuntime(logger,device,"ng-qa");
        REPORT("XNN runtime=%d",runtime!=NULL);
        if(runtime) {
            Handle stream=RuntimeCreateStream(runtime);
            REPORT("XNN stream=%d",stream!=NULL);
            if(stream) {
                int rc=StreamSynchronizeV2(stream);
                REPORT("XNN emptyStreamSync=%d",rc);
                RuntimeDestroyStream(stream);
            }
            DestroyRuntime(runtime);
        }
        uint8_t input[4096], output[4096]={0};
        for (size_t i=0;i<sizeof(input);i++) input[i]=(uint8_t)(i*37+11);
        void *allocation=NULL;
        int rc=DeviceMalloc(device,&allocation,sizeof(input));
        REPORT("XNN allocate=%d nonnull=%d",rc,allocation!=NULL);
        if(!rc && allocation) {
            int write=MemcpyFromDdrToDmaBuf(device,allocation,input,sizeof(input));
            int read=write ? -1 : MemcpyFromDmaBufToDdr(device,output,allocation,sizeof(output));
            int released=DeviceFree(device,allocation);
            REPORT("XNN bytes=%zu write=%d read=%d exact=%d free=%d",
                   sizeof(output),write,read,!read&&!memcmp(input,output,sizeof(output)),released);
        }
        DestroyDevice(device);
    }
    DestroyLogger(logger);
}

JNIEXPORT void JNICALL Java_dev_asl_ng_NpuTrialActivity_probe(JNIEnv *env,jobject self,jboolean matched) {
    (void)env; (void)self;
    REPORT("appUid=%d matched=%d",getuid(),matched);
    nnapi();
    void *lib=dlopen("libxnn_runtime.so",RTLD_NOW|RTLD_LOCAL);
    if(!lib) {REPORT("XNN unavailable %.240s",dlerror());return;}
    REPORT("XNN loaded");
    if(matched) xnn(lib);
    dlclose(lib);
}
