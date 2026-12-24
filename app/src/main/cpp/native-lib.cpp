/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2024 Fcitx5 for Android Contributors
 */
#include <jni.h>

#include <sys/stat.h>

#include <memory>
#include <future>
#include <fstream>

#include <android/log.h>

#include <uv.h>

#include <fcitx/instance.h>
#include <fcitx/addonmanager.h>
#include <fcitx/inputmethodentry.h>
#include <fcitx/inputmethodengine.h>
#include <fcitx/inputmethodmanager.h>
#include <fcitx/userinterfacemanager.h>
#include <fcitx/action.h>
#include <fcitx/statusarea.h>
#include <fcitx-utils/i18n.h>
#include <fcitx-utils/event.h>
#include <fcitx-utils/eventdispatcher.h>
#include <fcitx-utils/standardpath.h>
#include <fcitx-utils/stringutils.h>
#include <fcitx-config/iniparser.h>

#include <quickphrase_public.h>
#include <unicode_public.h>
#include <clipboard_public.h>

#include <libime/pinyin/pinyindictionary.h>
#include <libime/pinyin/pinyincontext.h>
#include <libime/pinyin/pinyinime.h>
#include <libime/core/languagemodel.h>
#include <libime/core/lattice.h>
#include <libime/core/userlanguagemodel.h>
#include <mutex>
#include <cmath>
#include <algorithm>
#include <unordered_set>
#include <sstream>
#include <unistd.h>
#include <libime/table/tablebaseddictionary.h>

#include <boost/iostreams/device/file_descriptor.hpp>
#include <boost/iostreams/stream_buffer.hpp>
#include "customphrase.h"

#include "androidaddonloader/androidaddonloader.h"
#include "androidfrontend/androidfrontend_public.h"
#include "jni-utils.h"
#include "nativestreambuf.h"
#include "helper-types.h"
#include "object-conversion.h"


class Fcitx {
public:
    Fcitx() = default;
    Fcitx(Fcitx const &) = delete;
    void operator=(Fcitx const &) = delete;

    static Fcitx &Instance() {
        static Fcitx instance;
        return instance;
    }

    static void setLogStream(std::ostream &stream, bool verbose) {
        fcitx::Log::setLogStream(stream);
        if (verbose) {
            fcitx::Log::setLogRule("*=5,notimedate");
        } else {
            fcitx::Log::setLogRule("notimedate");
        }
    }

    bool isRunning() {
        return p_instance != nullptr && p_dispatcher != nullptr && p_frontend != nullptr;
    }

    uv_loop_t *get_event_base() {
        fcitx::EventLoop &event_loop = p_instance->eventLoop();
        return static_cast<uv_loop_t *>(event_loop.nativeHandle());
    }

    int loopOnce() {
        return uv_run(get_event_base(), UV_RUN_ONCE);
    }

    void startup(const std::function<void(fcitx::AddonInstance *)> &setupCallback) {
        p_instance = std::make_unique<fcitx::Instance>(0, nullptr);
        p_instance->addonManager().registerLoader(std::make_unique<fcitx::AndroidSharedLibraryLoader>());
        p_dispatcher = std::make_unique<fcitx::EventDispatcher>();
        p_dispatcher->attach(&p_instance->eventLoop());
        p_instance->initialize();
        auto &addonMgr = p_instance->addonManager();
        p_frontend = addonMgr.addon("androidfrontend");
        p_quickphrase = addonMgr.addon("quickphrase");
        p_unicode = addonMgr.addon("unicode");
        p_clipboard = addonMgr.addon("clipboard", true);
        setupCallback(p_frontend);
    }

    void reloadConfig() {
        p_instance->reloadConfig();
        p_instance->refresh();
        auto &addonManager = p_instance->addonManager();
        for (const auto category: {fcitx::AddonCategory::InputMethod,
                                   fcitx::AddonCategory::Frontend,
                                   fcitx::AddonCategory::Loader,
                                   fcitx::AddonCategory::Module,
                                   fcitx::AddonCategory::UI}) {
            const auto names = addonManager.addonNames(category);
            for (const auto &name: names) {
                p_instance->reloadAddonConfig(name);
            }
        }
    }

    void sendKey(fcitx::Key key, bool up, int timestamp) {
        p_frontend->call<fcitx::IAndroidFrontend::keyEvent>(key, up, timestamp);
    }

    bool select(int idx) {
        return p_frontend->call<fcitx::IAndroidFrontend::selectCandidate>(idx);
    }

    bool isInputPanelEmpty() {
        return p_frontend->call<fcitx::IAndroidFrontend::isInputPanelEmpty>();
    }

    void resetInputContext() {
        p_frontend->call<fcitx::IAndroidFrontend::resetInputContext>();
    }

    void repositionCursor(int position) {
        p_frontend->call<fcitx::IAndroidFrontend::repositionCursor>(position);
    }

    void toggleInputMethod() {
        p_instance->toggle();
    }

    void nextInputMethod(bool forward) {
        p_instance->enumerate(forward);
    }

    std::vector<const fcitx::InputMethodEntry *> listInputMethods() {
        const auto &imMgr = p_instance->inputMethodManager();
        const auto &list = imMgr.currentGroup().inputMethodList();
        std::vector<const fcitx::InputMethodEntry *> entries;
        for (const auto &ime: list) {
            const auto *entry = imMgr.entry(ime.name());
            entries.emplace_back(entry);
        }
        return entries;
    }

    std::unique_ptr<InputMethodStatus> inputMethodStatus() {
        auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>();
        if (!ic) return nullptr;
        auto *entry = p_instance->inputMethodEntry(ic);
        auto *engine = p_instance->inputMethodEngine(ic);
        return std::make_unique<InputMethodStatus>(entry, engine, ic);
    }

    void setInputMethod(const std::string &ime) {
        auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>();
        if (!ic) return;
        // this method remembers input method for each InputContext,
        // while Instance::setCurrentInputMethod(std::string) doesn't
        p_instance->setCurrentInputMethod(ic, ime, true);
    }

    std::vector<const fcitx::InputMethodEntry *> availableInputMethods() {
        std::vector<const fcitx::InputMethodEntry *> entries;
        p_instance->inputMethodManager().foreachEntries([&](const auto &entry) {
            entries.emplace_back(&entry);
            return true;
        });
        return entries;
    }

    void setEnabledInputMethods(std::vector<std::string> &entries) {
        auto &imMgr = p_instance->inputMethodManager();
        fcitx::InputMethodGroup newGroup(imMgr.currentGroup().name());
        newGroup.setDefaultLayout("us");
        auto &list = newGroup.inputMethodList();
        for (const auto &e: entries) {
            list.emplace_back(e);
        }
        imMgr.setGroup(std::move(newGroup));
        imMgr.save();
    }

    static fcitx::RawConfig mergeConfigDesc(const fcitx::Configuration &conf) {
        fcitx::RawConfig topLevel;
        auto cfg = topLevel.get("cfg", true);
        conf.save(*cfg);
        auto desc = topLevel.get("desc", true);
        conf.dumpDescription(*desc);
        return topLevel;
    }

    std::unique_ptr<fcitx::RawConfig> getGlobalConfig() {
        const auto &configuration = p_instance->globalConfig().config();
        return std::make_unique<fcitx::RawConfig>(mergeConfigDesc(configuration));
    }

    void setGlobalConfig(const fcitx::RawConfig &config) {
        p_instance->globalConfig().load(config, true);
        if (p_instance->globalConfig().safeSave()) {
            p_instance->reloadConfig();
        }
    }

    fcitx::AddonInstance *getAddonInstance(const std::string &addon) {
        const auto *addonInfo = p_instance->addonManager().addonInfo(addon);
        if (!addonInfo || !addonInfo->isConfigurable()) {
            return nullptr;
        }
        return p_instance->addonManager().addon(addon, true);
    }

    std::unique_ptr<fcitx::RawConfig> getAddonConfig(const std::string &addonName) {
        const auto addonInstance = getAddonInstance(addonName);
        if (!addonInstance) {
            return nullptr;
        }
        const auto configuration = addonInstance->getConfig();
        if (!configuration) {
            return nullptr;
        }
        return std::make_unique<fcitx::RawConfig>(mergeConfigDesc(*configuration));
    }

    void setAddonConfig(const std::string &addonName, const fcitx::RawConfig &config) {
        auto addonInstance = getAddonInstance(addonName);
        if (!addonInstance) {
            return;
        }
        addonInstance->setConfig(config);
    }

    std::unique_ptr<fcitx::RawConfig> getAddonSubConfig(const std::string &addonName, const std::string &path) {
        const auto addonInstance = getAddonInstance(addonName);
        if (!addonInstance) {
            return nullptr;
        }
        const auto configuration = addonInstance->getSubConfig(path);
        if (!configuration) {
            return nullptr;
        }
        return std::make_unique<fcitx::RawConfig>(mergeConfigDesc(*configuration));
    }

    void setAddonSubConfig(const std::string &addonName, const std::string &path, const fcitx::RawConfig &config) {
        auto addonInstance = getAddonInstance(addonName);
        if (!addonInstance) {
            return;
        }
        addonInstance->setSubConfig(path, config);
    }

    std::unique_ptr<fcitx::RawConfig> getInputMethodConfig(const std::string &imName) {
        const auto *entry = p_instance->inputMethodManager().entry(imName);
        if (!entry || !entry->isConfigurable()) {
            return nullptr;
        }
        const auto *engine = p_instance->inputMethodEngine(imName);
        if (!engine) {
            return nullptr;
        }
        const auto configuration = engine->getConfigForInputMethod(*entry);
        if (!configuration) {
            return nullptr;
        }
        return std::make_unique<fcitx::RawConfig>(mergeConfigDesc(*configuration));
    }

    void setInputMethodConfig(const std::string &imName, const fcitx::RawConfig &config) {
        const auto *entry = p_instance->inputMethodManager().entry(imName);
        if (!entry || !entry->isConfigurable()) {
            return;
        }
        auto *engine = p_instance->inputMethodEngine(imName);
        if (!engine) {
            return;
        }
        engine->setConfigForInputMethod(*entry, config);
    }

    std::vector<AddonStatus> getAddons() {
        auto &globalConfig = p_instance->globalConfig();
        auto &addonManager = p_instance->addonManager();
        const auto &enabledAddons = globalConfig.enabledAddons();
        const std::unordered_set<std::string> enabledSet(enabledAddons.begin(), enabledAddons.end());
        const auto &disabledAddons = globalConfig.disabledAddons();
        const std::unordered_set<std::string>
                disabledSet(disabledAddons.begin(), disabledAddons.end());
        std::vector<AddonStatus> addons;
        for (const auto category: {fcitx::AddonCategory::InputMethod,
                                   fcitx::AddonCategory::Frontend,
                                   fcitx::AddonCategory::Loader,
                                   fcitx::AddonCategory::Module,
                                   fcitx::AddonCategory::UI}) {
            const auto names = addonManager.addonNames(category);
            for (const auto &name: names) {
                const auto *info = addonManager.addonInfo(name);
                if (!info) {
                    continue;
                }
                bool enabled = info->isDefaultEnabled();
                if (disabledSet.count(info->uniqueName())) {
                    enabled = false;
                } else if (enabledSet.count(info->uniqueName())) {
                    enabled = true;
                }
                addons.emplace_back(info, enabled);
            }
        }
        return addons;
    }

    void setAddonState(const std::map<std::string, bool> &state) {
        auto &globalConfig = p_instance->globalConfig();
        auto &addonManager = p_instance->addonManager();
        const auto &enabledAddons = globalConfig.enabledAddons();
        std::set<std::string> enabledSet(enabledAddons.begin(), enabledAddons.end());
        const auto &disabledAddons = globalConfig.disabledAddons();
        std::set<std::string> disabledSet(disabledAddons.begin(), disabledAddons.end());
        for (const auto &item: state) {
            const auto *info = addonManager.addonInfo(item.first);
            if (!info) {
                continue;
            }
            const bool enabled = item.second;
            const auto &uniqueName = info->uniqueName();
            if (enabled == info->isDefaultEnabled()) {
                enabledSet.erase(uniqueName);
                disabledSet.erase(uniqueName);
            } else if (enabled) {
                enabledSet.insert(uniqueName);
                disabledSet.erase(uniqueName);
            } else {
                enabledSet.erase(uniqueName);
                disabledSet.insert(uniqueName);
            }
        }
        globalConfig.setEnabledAddons({enabledSet.begin(), enabledSet.end()});
        globalConfig.setDisabledAddons({disabledSet.begin(), disabledSet.end()});
        globalConfig.safeSave();
        p_instance->reloadConfig();
    }

    void triggerQuickPhrase() {
        if (!p_quickphrase) return;
        auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>();
        if (!ic) return;
        p_quickphrase->call<fcitx::IQuickPhrase::trigger>(
                ic, "", "", "", "", fcitx::Key{FcitxKey_None}
        );
    }

    void triggerUnicode() {
        if (!p_unicode) return;
        auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>();
        if (!ic) return;
        p_unicode->call<fcitx::IUnicode::trigger>(ic);
    }

    void setClipboard(const std::string &string, bool password) {
        if (!p_clipboard) return;
        p_clipboard->call<fcitx::IClipboard::setClipboardV2>("", string, password);
    }

    void focusInputContext(bool focus) {
        if (!p_frontend) return;
        p_frontend->call<fcitx::IAndroidFrontend::focusInputContext>(focus);
    }

    void activateInputContext(int uid, const std::string &pkgName) {
        if (!p_frontend) return;
        p_frontend->call<fcitx::IAndroidFrontend::activateInputContext>(uid, pkgName);
    }

    void deactivateInputContext(int uid) {
        if (!p_frontend) return;
        p_frontend->call<fcitx::IAndroidFrontend::deactivateInputContext>(uid);
    }

    void setCapabilityFlags(uint64_t flags) {
        if (!p_frontend) return;
        p_frontend->call<fcitx::IAndroidFrontend::setCapabilityFlags>(flags);
    }

    std::vector<ActionEntity> statusAreaActions() {
        auto actions = std::vector<ActionEntity>();
        auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>();
        if (!ic) return actions;
        for (auto group: {fcitx::StatusGroup::BeforeInputMethod,
                          fcitx::StatusGroup::InputMethod,
                          fcitx::StatusGroup::AfterInputMethod}) {
            for (auto act: ic->statusArea().actions(group)) {
                actions.emplace_back(act, ic);
            }
        }
        return actions;
    }

    void activateAction(int id) {
        auto *ic = p_frontend->call<fcitx::IAndroidFrontend::activeInputContext>();
        if (!ic) return;
        auto action = p_instance->userInterfaceManager().lookupActionById(id);
        if (!action) return;
        action->activate(ic);
    }

    std::vector<CandidateEntity> getCandidates(int offset, int limit) {
        return p_frontend->call<fcitx::IAndroidFrontend::getCandidates>(offset, limit);
    }

    std::vector<CandidateActionEntity> getCandidateActions(int idx) {
        auto actions = std::vector<CandidateActionEntity>();
        for (const auto &a: p_frontend->call<fcitx::IAndroidFrontend::getCandidateActions>(idx)) {
            actions.emplace_back(a);
        }
        return actions;
    }

    void triggerCandidateAction(int idx, int actionIdx) {
        return p_frontend->call<fcitx::IAndroidFrontend::triggerCandidateAction>(idx, actionIdx);
    }

    void setCandidatePagingMode(int mode) {
        return p_frontend->call<fcitx::IAndroidFrontend::setCandidatePagingMode>(mode);
    }

    void offsetCandidatePage(int delta) {
        return p_frontend->call<fcitx::IAndroidFrontend::offsetCandidatePage>(delta);
    }

    void triggerCandidateListTabAction(int id) {
        return p_frontend->call<fcitx::IAndroidFrontend::triggerCandidateListTabAction>(id);
    }

    void save() {
        p_instance->save();
    }

    void exit() {
        // Make sure that the exec doesn't get blocked
        uv_stop(get_event_base());
        // Normally, we would use exec to drive the event loop.
        // Since we are calling loopOnce in JVM repeatedly, we shouldn't have used this function.
        // However, exit events would lose chance to be called in this case.
        // To fix that, we call exec on exit to execute exit events.
        p_instance->eventLoop().exec();
        p_dispatcher->detach();
        p_instance->exit();
        resetGlobalPointers();
    }

    void scheduleEmpty() {
        p_dispatcher->schedule(nullptr);
    }

private:
    std::unique_ptr<fcitx::Instance> p_instance;
    std::unique_ptr<fcitx::EventDispatcher> p_dispatcher;
    fcitx::AddonInstance *p_frontend = nullptr;
    fcitx::AddonInstance *p_quickphrase = nullptr;
    fcitx::AddonInstance *p_unicode = nullptr;
    fcitx::AddonInstance *p_clipboard = nullptr;

    void resetGlobalPointers() {
        p_instance.reset();
        p_dispatcher.reset();
        p_frontend = nullptr;
        p_quickphrase = nullptr;
        p_unicode = nullptr;
        p_clipboard = nullptr;
    }
};

#define DO_IF_NOT_RUNNING(expr) \
    if (!Fcitx::Instance().isRunning()) { \
        FCITX_WARN() << "Fcitx is not running!"; \
        expr; \
    }
#define RETURN_IF_NOT_RUNNING DO_IF_NOT_RUNNING(return)
#define RETURN_VALUE_IF_NOT_RUNNING(v) DO_IF_NOT_RUNNING(return (v))

GlobalRefSingleton *GlobalRef;

JNIEXPORT jint JNICALL
JNI_OnLoad(JavaVM *jvm, void * /* reserved */) {
    GlobalRef = new GlobalRefSingleton(jvm);
    // return supported JNI version; or it will crash
    return JNI_VERSION_1_6;
}

#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wunused-parameter"

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setupLogStream(JNIEnv *env, jclass clazz, jboolean verbose) {
    static native_streambuf log_streambuf;
    static std::ostream stream(&log_streambuf);
    Fcitx::setLogStream(stream, verbose);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_startupFcitx(
        JNIEnv *env, jclass clazz,
        jstring locale,
        jstring appData,
        jstring appLib,
        jstring extData,
        jstring extCache,
        jobjectArray extDomains) {
    if (Fcitx::Instance().isRunning()) {
        FCITX_ERROR() << "Fcitx is already running!";
        return;
    }
    FCITX_INFO() << "Starting...";

    auto locale_ = CString(env, locale);
    auto appData_ = CString(env, appData);
    auto appLib_ = CString(env, appLib);
    auto extData_ = CString(env, extData);
    auto extCache_ = CString(env, extCache);

    const std::string lang_ = fcitx::stringutils::split(*locale_, ":")[0];
    const std::string config_home = fcitx::stringutils::joinPath(*extData_, "config");
    const std::string data_home = fcitx::stringutils::joinPath(*extData_, "data");
    const std::string usr_share = fcitx::stringutils::joinPath(*appData_, "usr", "share");
    const std::string locale_dir = fcitx::stringutils::joinPath(usr_share, "locale");
    const std::string libime_data = fcitx::stringutils::concat(
            fcitx::stringutils::joinPath(*extData_, "data", "libime"), ":",
            fcitx::stringutils::joinPath(usr_share, "libime")
    );
    const std::string lua_path = fcitx::stringutils::concat(
            fcitx::stringutils::joinPath(data_home, "lua", "?.lua"), ";",
            fcitx::stringutils::joinPath(data_home, "lua", "?", "init.lua"), ";",
            fcitx::stringutils::joinPath(usr_share, "lua", "5.4", "?.lua"), ";",
            fcitx::stringutils::joinPath(usr_share, "lua", "5.4", "?", "init.lua"), ";",
            ";" // double semicolon, for default path defined in luaconf.h
    );
    const std::string lua_cpath = fcitx::stringutils::concat(
            fcitx::stringutils::joinPath(data_home, "lua", "?.so"), ";",
            fcitx::stringutils::joinPath(usr_share, "lua", "5.4", "?.so"), ";",
            ";"
    );

    // prevent StandardPath from resolving it's hardcoded installation path
    // setenv("SKIP_FCITX_PATH", "1", 1);
    // for fcitx default profile [DefaultInputMethod]
    setenv("LANG", lang_.c_str(), 1);
    // for libintl-lite loading gettext .mo translations
    setenv("LANGUAGE", locale_, 1);
    // for fcitx i18nstring loading translations in .conf files
    setenv("FCITX_LOCALE", locale_, 1);
    setenv("HOME", extData_, 1);
    // system StandardPath::Type::Data
    setenv("XDG_DATA_DIRS", usr_share.c_str(), 1);
    // user StandardPath::Type::PkgConfig
    setenv("FCITX_CONFIG_HOME", config_home.c_str(), 1);
    // user StandardPath::Type::PkgData
    setenv("FCITX_DATA_HOME", data_home.c_str(), 1);
    // system StandardPath::Type::Addon
    setenv("FCITX_ADDON_DIRS", appLib_, 1);
    // libime language model dir
    setenv("LIBIME_MODEL_DIRS", libime_data.c_str(), 1);
    // user StandardPath::Type::Data
    setenv("XDG_DATA_HOME", data_home.c_str(), 1);
    // user StandardPath::Type::Cache
    setenv("XDG_CACHE_HOME", extCache_, 1);
    // user StandardPath::Type::Config
    setenv("XDG_CONFIG_HOME", config_home.c_str(), 1);
    // user StandardPath::Type::Runtime
    setenv("XDG_RUNTIME_DIR", extCache_, 1);
    setenv("LUA_PATH", lua_path.c_str(), 1);
    setenv("LUA_CPATH", lua_cpath.c_str(), 1);

    const char *locale_dir_char = locale_dir.c_str();
    fcitx::registerDomain("fcitx5", locale_dir_char);
    fcitx::registerDomain("fcitx5-lua", locale_dir_char);
    fcitx::registerDomain("fcitx5-chinese-addons", locale_dir_char);
    fcitx::registerDomain("fcitx5-android", locale_dir_char);

    const int extDomainsSize = env->GetArrayLength(extDomains);
    for (int i = 0; i < extDomainsSize; i++) {
        auto domain = JRef<jstring>(env, env->GetObjectArrayElement(extDomains, i));
        fcitx::registerDomain(CString(env, domain), locale_dir_char);
    }

    auto candidateListCallback = [](const std::vector<CandidateEntity> &candidates, const int total) {
        auto env = GlobalRef->AttachEnv();
        auto candidatesArray = JRef<jobjectArray>(env, env->NewObjectArray(static_cast<int>(candidates.size()), GlobalRef->Candidate, nullptr));
        int i = 0;
        for (const auto &candidate: candidates) {
            env->SetObjectArrayElement(candidatesArray, i++, candidateEntityToObject(env, candidate));
        }
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(2, GlobalRef->Object, nullptr));
        auto candidatesCount = JRef(env, env->NewObject(GlobalRef->Integer, GlobalRef->IntegerInit, total));
        env->SetObjectArrayElement(vararg, 0, *candidatesCount);
        env->SetObjectArrayElement(vararg, 1, *candidatesArray);
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 0, *vararg);
    };
    auto commitStringCallback = [](const std::string &str, const int cursor) {
        auto env = GlobalRef->AttachEnv();
        auto stringCursor = JRef(env, env->NewObject(GlobalRef->Integer, GlobalRef->IntegerInit, cursor));
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(2, GlobalRef->Object, nullptr));
        env->SetObjectArrayElement(vararg, 0, JString(env, str));
        env->SetObjectArrayElement(vararg, 1, stringCursor);
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 1, *vararg);
    };
    auto preeditCallback = [](const fcitx::Text &clientPreedit) {
        auto env = GlobalRef->AttachEnv();
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(1, GlobalRef->FormattedText, nullptr));
        env->SetObjectArrayElement(vararg, 0, fcitxTextToJObject(env, clientPreedit));
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 2, *vararg);
    };
    auto inputPanelCallback = [](const fcitx::Text &preedit, const fcitx::Text &auxUp, const fcitx::Text &auxDown, const std::vector<CandidateActionEntity> &tabs) {
        auto env = GlobalRef->AttachEnv();
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(4, GlobalRef->Object, nullptr));
        env->SetObjectArrayElement(vararg, 0, fcitxTextToJObject(env, preedit));
        env->SetObjectArrayElement(vararg, 1, fcitxTextToJObject(env, auxUp));
        env->SetObjectArrayElement(vararg, 2, fcitxTextToJObject(env, auxDown));
        auto tabsArray = JRef<jobjectArray>(env, env->NewObjectArray(static_cast<int>(tabs.size()), GlobalRef->CandidateAction, nullptr));
        int i = 0;
        for (const auto &tab: tabs) {
            env->SetObjectArrayElement(tabsArray, i++, fcitxCandidateActionToObject(env, tab));
        }
        env->SetObjectArrayElement(vararg, 3, *tabsArray);
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 3, *vararg);
    };
    auto readyCallback = []() {
        auto env = GlobalRef->AttachEnv();
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(0, GlobalRef->Object, nullptr));
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 4, *vararg);
    };
    auto keyEventCallback = [](const int sym, const uint32_t states, const uint32_t unicode, const bool up, const int timestamp) {
        auto env = GlobalRef->AttachEnv();
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(5, GlobalRef->Object, nullptr));
        env->SetObjectArrayElement(vararg, 0, env->NewObject(GlobalRef->Integer, GlobalRef->IntegerInit, sym));
        env->SetObjectArrayElement(vararg, 1, env->NewObject(GlobalRef->Integer, GlobalRef->IntegerInit, states));
        env->SetObjectArrayElement(vararg, 2, env->NewObject(GlobalRef->Integer, GlobalRef->IntegerInit, unicode));
        env->SetObjectArrayElement(vararg, 3, env->NewObject(GlobalRef->Boolean, GlobalRef->BooleanInit, up));
        env->SetObjectArrayElement(vararg, 4, env->NewObject(GlobalRef->Integer, GlobalRef->IntegerInit, timestamp));
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 5, *vararg);
    };
    auto imChangeCallback = [](const InputMethodStatus &status) {
        auto env = GlobalRef->AttachEnv();
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(2, GlobalRef->Object, nullptr));
        auto obj = JRef(env, fcitxInputMethodStatusToJObject(env, status));
        env->SetObjectArrayElement(vararg, 0, obj);
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 6, *vararg);
    };
    auto statusAreaUpdateCallback = [](const std::vector<ActionEntity> &actions, const InputMethodStatus &status) {
        auto env = GlobalRef->AttachEnv();
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(2, GlobalRef->Object, nullptr));
        auto actionArray = JRef<jobjectArray>(env, env->NewObjectArray(static_cast<int>(actions.size()), GlobalRef->Action, nullptr));
        int i = 0;
        for (const auto &a: actions) {
            auto obj = JRef(env, fcitxActionToJObject(env, a));
            env->SetObjectArrayElement(actionArray, i++, obj);
        }
        env->SetObjectArrayElement(vararg, 0, actionArray);
        auto statusObj = JRef(env, fcitxInputMethodStatusToJObject(env, status));
        env->SetObjectArrayElement(vararg, 1, statusObj);
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 7, *vararg);
    };
    auto deleteSurroundingCallback = [](const int before, const int after) {
        std::array<int, 2> arr{before, after};
        auto env = GlobalRef->AttachEnv();
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(1, GlobalRef->Object, nullptr));
        auto intArray = JRef<jintArray>(env, env->NewIntArray(2));
        env->SetIntArrayRegion(intArray, 0, 2, arr.data());
        env->SetObjectArrayElement(vararg, 0, intArray);
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 8, *vararg);
    };
    auto pagedCandidateCallback = [](const PagedCandidateEntity &paged) {
        auto env = GlobalRef->AttachEnv();
        const int size = static_cast<int>(paged.candidates.size());
        if (size == 0) {
            auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(0, GlobalRef->Object, nullptr));
            env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 9, *vararg);
            return;
        }
        auto candidatesArray = JRef<jobjectArray>(env, env->NewObjectArray(size, GlobalRef->Candidate, nullptr));
        for (int i = 0; i < size; ++i) {
            env->SetObjectArrayElement(candidatesArray, i, candidateEntityToObject(env, paged.candidates[i]));
        }
        auto cursorIndex = JRef(env, env->NewObject(GlobalRef->Integer, GlobalRef->IntegerInit, paged.cursorIndex));
        auto layoutHint = JRef(env, env->NewObject(GlobalRef->Integer, GlobalRef->IntegerInit, static_cast<int>(paged.layoutHint)));
        auto hasPrev = JRef(env, env->NewObject(GlobalRef->Boolean, GlobalRef->BooleanInit, paged.hasPrev));
        auto hasNext = JRef(env, env->NewObject(GlobalRef->Boolean, GlobalRef->BooleanInit, paged.hasNext));
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(5, GlobalRef->Object, nullptr));
        env->SetObjectArrayElement(vararg, 0, candidatesArray);
        env->SetObjectArrayElement(vararg, 1, cursorIndex);
        env->SetObjectArrayElement(vararg, 2, layoutHint);
        env->SetObjectArrayElement(vararg, 3, hasPrev);
        env->SetObjectArrayElement(vararg, 4, hasNext);
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 9, *vararg);
    };
    auto switchInputMethodCallback = [](const int reason, const std::string &oldIM) {
        auto env = GlobalRef->AttachEnv();
        auto vararg = JRef<jobjectArray>(env, env->NewObjectArray(2, GlobalRef->Object, nullptr));
        auto reasonInteger = JRef(env, env->NewObject(GlobalRef->Integer, GlobalRef->IntegerInit, reason));
        env->SetObjectArrayElement(vararg, 0, reasonInteger);
        env->SetObjectArrayElement(vararg, 1, JString(env, oldIM));
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->HandleFcitxEvent, 10, *vararg);
    };
    auto toastCallback = [](const std::string &s) {
        auto env = GlobalRef->AttachEnv();
        env->CallStaticVoidMethod(GlobalRef->Fcitx, GlobalRef->ShowToast, *JString(env, s));
    };

    umask(007);
    fcitx::StandardPaths::global().syncUmask();

    Fcitx::Instance().startup([&](auto *androidfrontend) {
        FCITX_INFO() << "Setting up callback";
        readyCallback();
        androidfrontend->template call<fcitx::IAndroidFrontend::setCandidateListCallback>(candidateListCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setCommitStringCallback>(commitStringCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setPreeditCallback>(preeditCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setInputPanelCallback>(inputPanelCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setKeyEventCallback>(keyEventCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setInputMethodChangeCallback>(imChangeCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setStatusAreaUpdateCallback>(statusAreaUpdateCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setDeleteSurroundingCallback>(deleteSurroundingCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setPagedCandidateCallback>(pagedCandidateCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setSwitchInputMethodCallback>(switchInputMethodCallback);
        androidfrontend->template call<fcitx::IAndroidFrontend::setToastCallback>(toastCallback);
    });
    FCITX_INFO() << "Finishing startup";
}

extern "C"
JNIEXPORT jstring JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_getFcitxTranslation(JNIEnv *env, jclass clazz, jstring domain, jstring str) {
    const char *t = fcitx::translateDomain(*CString(env, domain), *CString(env, str));
    return env->NewStringUTF(t);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_exitFcitx(JNIEnv *env, jclass clazz) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().exit();
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_saveFcitxState(JNIEnv *env, jclass clazz) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().save();
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_reloadFcitxConfig(JNIEnv *env, jclass clazz) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().reloadConfig();
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_sendKeyToFcitxString(JNIEnv *env, jclass clazz, jstring key, jint state, jint code, jboolean up, jint timestamp) {
    RETURN_IF_NOT_RUNNING
    fcitx::Key parsedKey{fcitx::Key::keySymFromString(CString(env, key)),
                         fcitx::KeyStates(static_cast<uint32_t>(state)),
                         code + /* evdev offset */ 8};
    Fcitx::Instance().sendKey(parsedKey, up, timestamp);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_sendKeyToFcitxChar(JNIEnv *env, jclass clazz, jchar c, jint state, jint code, jboolean up, jint timestamp) {
    RETURN_IF_NOT_RUNNING
    const fcitx::Key parsedKey{fcitx::Key::keySymFromString(reinterpret_cast<const char *>(&c)),
                               fcitx::KeyStates(static_cast<uint32_t>(state)),
                               code + /* evdev offset */ 8};
    Fcitx::Instance().sendKey(parsedKey, up, timestamp);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_sendKeySymToFcitx(JNIEnv *env, jclass clazz, jint sym, jint state, jint code, jboolean up, jint timestamp) {
    RETURN_IF_NOT_RUNNING
    fcitx::Key key{fcitx::KeySym(static_cast<uint32_t>(sym)),
                   fcitx::KeyStates(static_cast<uint32_t>(state)),
                   code + /* evdev offset */ 8};
    Fcitx::Instance().sendKey(key, up, timestamp);
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_selectCandidate(JNIEnv *env, jclass clazz, jint idx) {
    RETURN_VALUE_IF_NOT_RUNNING(false)
    return Fcitx::Instance().select(idx);
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_isInputPanelEmpty(JNIEnv *env, jclass clazz) {
    RETURN_VALUE_IF_NOT_RUNNING(true)
    return Fcitx::Instance().isInputPanelEmpty();
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_resetInputContext(JNIEnv *env, jclass clazz) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().resetInputContext();
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_repositionCursor(JNIEnv *env, jclass clazz, jint position) {
    FCITX_DEBUG() << "repositionCursor: to " << position;
    Fcitx::Instance().repositionCursor(position);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_toggleInputMethod(JNIEnv *env, jclass clazz) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().toggleInputMethod();
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_nextInputMethod(JNIEnv *env, jclass clazz, jboolean forward) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().nextInputMethod(forward == JNI_TRUE);
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_listInputMethods(JNIEnv *env, jclass clazz) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    const auto entries = Fcitx::Instance().listInputMethods();
    return fcitxInputMethodEntriesToJObjectArray(env, entries);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_inputMethodStatus(JNIEnv *env, jclass clazz) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    auto status = Fcitx::Instance().inputMethodStatus();
    if (!status) return nullptr;
    return fcitxInputMethodStatusToJObject(env, *status);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setInputMethod(JNIEnv *env, jclass clazz, jstring ime) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().setInputMethod(CString(env, ime));
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_availableInputMethods(JNIEnv *env, jclass clazz) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    auto entries = Fcitx::Instance().availableInputMethods();
    return fcitxInputMethodEntriesToJObjectArray(env, entries);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setEnabledInputMethods(JNIEnv *env, jclass clazz, jobjectArray array) {
    RETURN_IF_NOT_RUNNING
    int size = env->GetArrayLength(array);
    std::vector<std::string> entries;
    for (int i = 0; i < size; i++) {
        auto string = JRef<jstring>(env, env->GetObjectArrayElement(array, i));
        entries.emplace_back(CString(env, string));
    }
    Fcitx::Instance().setEnabledInputMethods(entries);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_getFcitxGlobalConfig(JNIEnv *env, jclass clazz) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    auto cfg = Fcitx::Instance().getGlobalConfig();
    return fcitxRawConfigToJObject(env, *cfg);
}

extern "C"
JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_getFcitxAddonConfig(JNIEnv *env, jclass clazz, jstring addon) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    auto result = Fcitx::Instance().getAddonConfig(CString(env, addon));
    return result ? fcitxRawConfigToJObject(env, *result) : nullptr;
}

extern "C"
JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_getFcitxAddonSubConfig(JNIEnv *env, jclass clazz, jstring addon, jstring path) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    auto result = Fcitx::Instance().getAddonSubConfig(CString(env, addon), CString(env, path));
    return result ? fcitxRawConfigToJObject(env, *result) : nullptr;
}

extern "C"
JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_getFcitxInputMethodConfig(JNIEnv *env, jclass clazz, jstring im) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    auto result = Fcitx::Instance().getInputMethodConfig(CString(env, im));
    return result ? fcitxRawConfigToJObject(env, *result) : nullptr;
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setFcitxGlobalConfig(JNIEnv *env, jclass clazz, jobject config) {
    RETURN_IF_NOT_RUNNING
    auto rawConfig = jobjectToRawConfig(env, config);
    Fcitx::Instance().setGlobalConfig(rawConfig);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setFcitxAddonConfig(JNIEnv *env, jclass clazz, jstring addon, jobject config) {
    RETURN_IF_NOT_RUNNING
    auto rawConfig = jobjectToRawConfig(env, config);
    Fcitx::Instance().setAddonConfig(CString(env, addon), rawConfig);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setFcitxAddonSubConfig(JNIEnv *env, jclass clazz, jstring addon, jstring path, jobject config) {
    RETURN_IF_NOT_RUNNING
    auto rawConfig = jobjectToRawConfig(env, config);
    Fcitx::Instance().setAddonSubConfig(CString(env, addon), CString(env, path), rawConfig);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setFcitxInputMethodConfig(JNIEnv *env, jclass clazz, jstring im, jobject config) {
    RETURN_IF_NOT_RUNNING
    auto rawConfig = jobjectToRawConfig(env, config);
    Fcitx::Instance().setInputMethodConfig(CString(env, im), rawConfig);
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_getFcitxAddons(JNIEnv *env, jclass clazz) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    const auto &addons = Fcitx::Instance().getAddons();
    jobjectArray array = env->NewObjectArray(static_cast<int>(addons.size()), GlobalRef->AddonInfo, nullptr);
    int i = 0;
    for (const auto addon: addons) {
        auto obj = JRef(env, fcitxAddonStatusToJObject(env, addon));
        env->SetObjectArrayElement(array, i++, obj);
    }
    return array;
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setFcitxAddonState(JNIEnv *env, jclass clazz, jobjectArray name, jbooleanArray state) {
    RETURN_IF_NOT_RUNNING
    int nameLength = env->GetArrayLength(name);
    int stateLength = env->GetArrayLength(state);
    if (nameLength != stateLength) {
        FCITX_WARN() << "Addon name and state length mismatch!";
        return;
    }
    std::map<std::string, bool> map;
    const auto enabled = env->GetBooleanArrayElements(state, nullptr);
    for (int i = 0; i < nameLength; i++) {
        auto jName = JRef<jstring>(env, env->GetObjectArrayElement(name, i));
        map.emplace(CString(env, jName), enabled[i]);
    }
    env->ReleaseBooleanArrayElements(state, enabled, JNI_ABORT);
    Fcitx::Instance().setAddonState(map);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_triggerQuickPhraseInput(JNIEnv *env, jclass clazz) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().triggerQuickPhrase();
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_triggerUnicodeInput(JNIEnv *env, jclass clazz) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().triggerUnicode();
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setFcitxClipboard(JNIEnv *env, jclass clazz, jstring string, jboolean password) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().setClipboard(CString(env, string), password == JNI_TRUE);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_focusInputContext(JNIEnv *env, jclass clazz, jboolean focus) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().focusInputContext(focus);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_focusInputContextOutIn(JNIEnv *env, jclass clazz) {
    RETURN_IF_NOT_RUNNING
    auto &instance = Fcitx::Instance();
    instance.focusInputContext(false);
    instance.focusInputContext(true);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_activateInputContext(JNIEnv *env, jclass clazz, jint uid, jstring pkg_name) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().activateInputContext(uid, CString(env, pkg_name));
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_deactivateInputContext(JNIEnv *env, jclass clazz, jint uid) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().deactivateInputContext(uid);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setCapabilityFlags(JNIEnv *env, jclass clazz, jlong flags) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().setCapabilityFlags(static_cast<uint64_t>(flags));
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_getFcitxStatusAreaActions(JNIEnv *env, jclass clazz) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    const auto actions = Fcitx::Instance().statusAreaActions();
    int size = static_cast<int>(actions.size());
    jobjectArray array = env->NewObjectArray(size, GlobalRef->Action, nullptr);
    for (int i = 0; i < size; i++) {
        auto obj = JRef(env, fcitxActionToJObject(env, actions[i]));
        env->SetObjectArrayElement(array, i, obj);
    }
    return array;
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_activateUserInterfaceAction(JNIEnv *env, jclass clazz, jint id) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().activateAction(static_cast<int>(id));
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_getFcitxCandidates(JNIEnv *env, jclass clazz, jint offset, jint limit) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    auto candidates = Fcitx::Instance().getCandidates(static_cast<int>(offset), static_cast<int>(limit));
    int size = static_cast<int>(candidates.size());
    jobjectArray array = env->NewObjectArray(size, GlobalRef->Candidate, nullptr);
    for (int i = 0; i < size; i++) {
        auto obj = JRef(env, candidateEntityToObject(env, candidates[i]));
        env->SetObjectArrayElement(array, i, obj);
    }
    return array;
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_getFcitxCandidateActions(JNIEnv *env, jclass clazz, jint idx) {
    RETURN_VALUE_IF_NOT_RUNNING(nullptr)
    auto actions = Fcitx::Instance().getCandidateActions(idx);
    int size = static_cast<int>(actions.size());
    jobjectArray array = env->NewObjectArray(size, GlobalRef->CandidateAction, nullptr);
    for (int i = 0; i < size; i++) {
        auto obj = JRef(env, fcitxCandidateActionToObject(env, actions[i]));
        env->SetObjectArrayElement(array, i, obj);
    }
    return array;
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_triggerFcitxCandidateAction(JNIEnv *env, jclass clazz, jint idx, jint action_idx) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().triggerCandidateAction(idx, action_idx);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_setFcitxCandidatePagingMode(JNIEnv *env, jclass clazz, jint mode) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().setCandidatePagingMode(mode);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_offsetFcitxCandidatePage(JNIEnv *env, jclass clazz, jint delta) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().offsetCandidatePage(delta);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_triggerFcitxCandidateListTabAction(JNIEnv *env, jclass clazz, jint id) {
    RETURN_IF_NOT_RUNNING
    Fcitx::Instance().triggerCandidateListTabAction(id);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_loopOnce(JNIEnv *env, jclass clazz) {
    Fcitx::Instance().loopOnce();
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_Fcitx_scheduleEmpty(JNIEnv *env, jclass clazz) {
    Fcitx::Instance().scheduleEmpty();
}

extern "C"
JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_core_Key_parse(JNIEnv *env, jclass clazz, jstring raw) {
    fcitx::Key key(*CString(env, raw));
    return env->NewObject(
            GlobalRef->Key,
            GlobalRef->KeyInit,
            key.sym(),
            key.states(),
            *JString(env, key.toString(fcitx::KeyStringFormat::Portable)),
            *JString(env, key.toString(fcitx::KeyStringFormat::Localized))
    );
}

extern "C"
JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_core_Key_create(JNIEnv *env, jclass clazz, jint sym, jint states) {
    fcitx::Key key{fcitx::KeySym(static_cast<uint32_t>(sym)),
                   fcitx::KeyStates(static_cast<uint32_t>(states))};
    return env->NewObject(
            GlobalRef->Key,
            GlobalRef->KeyInit,
            key.sym(),
            key.states(),
            *JString(env, key.toString(fcitx::KeyStringFormat::Portable)),
            *JString(env, key.toString(fcitx::KeyStringFormat::Localized))
    );
}

namespace {
std::mutex g_queryMutex;
std::unique_ptr<libime::PinyinIME> g_queryIme;
bool g_queryFailed = false;

libime::PinyinIME *queryIme() {
    if (g_queryIme || g_queryFailed) return g_queryIme.get();
    try {
        auto ime = std::make_unique<libime::PinyinIME>(
                std::make_unique<libime::PinyinDictionary>(),
                std::make_unique<libime::UserLanguageModel>(
                        libime::DefaultLanguageModelResolver::instance()
                                .languageModelFileForLanguage("zh_CN")));
        const char *dirs = getenv("LIBIME_MODEL_DIRS");
        std::string all = dirs ? dirs : "";
        bool loaded = false;
        size_t pos = 0;
        while (pos <= all.size() && !loaded) {
            size_t end = all.find(':', pos);
            if (end == std::string::npos) end = all.size();
            std::string path = all.substr(pos, end - pos) + "/sc.dict";
            if (access(path.c_str(), R_OK) == 0) {
                ime->dict()->load(libime::PinyinDictionary::SystemDict, path.c_str(),
                                  libime::PinyinDictFormat::Binary);
                loaded = true;
            }
            pos = end + 1;
        }
        if (!loaded) {
            g_queryFailed = true;
            return nullptr;
        }
        g_queryIme = std::move(ime);
    } catch (...) {
        g_queryFailed = true;
    }
    return g_queryIme.get();
}
} // namespace

extern "C"
JNIEXPORT jstring JNICALL
Java_org_fcitx_fcitx5_android_core_PinyinNative_queryPinyin(JNIEnv *env, jclass clazz, jstring letters) {
    std::lock_guard<std::mutex> lock(g_queryMutex);
    try {
        auto *ime = queryIme();
        if (!ime) return env->NewStringUTF("");
        const char *chars = env->GetStringUTFChars(letters, nullptr);
        std::string input(chars ? chars : "");
        if (chars) env->ReleaseStringUTFChars(letters, chars);
        libime::PinyinContext ctx(ime);
        ctx.type(input);
        const auto &c = ctx.candidates();
        if (c.empty()) return env->NewStringUTF("");
        std::string out = c[0].toString() + "\t" + std::to_string(c[0].score());
        return env->NewStringUTF(out.c_str());
    } catch (...) {
        return env->NewStringUTF("");
    }
}


// ---------------------------------------------------------------- glide typing
namespace glide {
struct Lex {
    std::vector<std::string> words;
    std::vector<uint32_t> bucket[26][26];
    bool ready = false;
};
Lex g_en;
Lex g_py;
std::mutex g_mutex;

void lexAdd(Lex &lex, const std::string &w) {
    if (w.size() < 2) return;
    for (char c: w) {
        if (c < 'a' || c > 'z') return;
    }
    lex.words.push_back(w);
    lex.bucket[w.front() - 'a'][w.back() - 'a'].push_back((uint32_t) lex.words.size() - 1);
}

struct P {
    float x, y;
};

float pathLen(const std::vector<P> &p) {
    float l = 0;
    for (size_t i = 1; i < p.size(); ++i) l += std::hypot(p[i].x - p[i - 1].x, p[i].y - p[i - 1].y);
    return l;
}

std::vector<P> resample(const std::vector<P> &in, int n) {
    std::vector<P> out;
    out.reserve(n);
    if (in.empty()) return out;
    if (in.size() == 1) {
        out.assign(n, in[0]);
        return out;
    }
    std::vector<float> cum(in.size(), 0.f);
    for (size_t i = 1; i < in.size(); ++i)
        cum[i] = cum[i - 1] + std::hypot(in[i].x - in[i - 1].x, in[i].y - in[i - 1].y);
    float total = cum.back();
    if (total < 1e-3f) {
        out.assign(n, in[0]);
        return out;
    }
    size_t seg = 1;
    for (int k = 0; k < n; ++k) {
        float target = total * (float) k / (float) (n - 1);
        while (seg < in.size() - 1 && cum[seg] < target) ++seg;
        float segLen = cum[seg] - cum[seg - 1];
        float t = segLen > 1e-6f ? (target - cum[seg - 1]) / segLen : 0.f;
        out.push_back({in[seg - 1].x + (in[seg].x - in[seg - 1].x) * t,
                       in[seg - 1].y + (in[seg].y - in[seg - 1].y) * t});
    }
    return out;
}

struct Cand {
    float g;  // geometry score: path distance + start/end anchoring, lower is better
    uint32_t idx;
};

// points where the finger clearly changes direction: these almost always sit on an intended letter
std::vector<P> findTurns(const std::vector<P> &p, float kw) {
    std::vector<P> turns;
    const int n = (int) p.size();
    const int w = 4;
    if (n < 2 * w + 1) return turns;
    std::vector<float> ang(n, 0.f);
    for (int i = w; i < n - w; ++i) {
        float ax = p[i].x - p[i - w].x, ay = p[i].y - p[i - w].y;
        float bx = p[i + w].x - p[i].x, by = p[i + w].y - p[i].y;
        float la = std::hypot(ax, ay), lb = std::hypot(bx, by);
        if (la < 0.15f * kw || lb < 0.15f * kw) continue;
        float cs = (ax * bx + ay * by) / (la * lb);
        cs = std::max(-1.f, std::min(1.f, cs));
        ang[i] = std::acos(cs) * 57.29578f;
    }
    for (int i = w; i < n - w; ++i) {
        if (ang[i] < 50.f) continue;
        bool localMax = true;
        for (int j = i - w; j <= i + w; ++j) {
            if (ang[j] > ang[i]) {
                localMax = false;
                break;
            }
        }
        if (!localMax) continue;
        if (!turns.empty() && std::hypot(p[i].x - turns.back().x, p[i].y - turns.back().y) < 0.5f * kw) continue;
        turns.push_back(p[i]);
    }
    return turns;
}

std::vector<std::string> decodeImpl(int kind, const std::vector<float> &pts,
                                    const std::vector<float> &keys, int maxResults) {
    std::vector<std::string> out;
    if (pts.size() < 8 || keys.size() < 54) return out;
    const float kw = keys[52];
    if (!(kw > 1.f)) return out;
    const int N = 48;
    std::vector<P> raw;
    for (size_t i = 0; i + 1 < pts.size(); i += 2) raw.push_back({pts[i], pts[i + 1]});
    const float L = pathLen(raw);
    if (L < kw * 0.8f) return out;
    std::vector<P> user = resample(raw, N);
    const std::vector<P> turns = findTurns(resample(raw, 64), kw);
    const P s = raw.front();
    const P e = raw.back();
    std::vector<int> starts, ends;
    for (int c = 0; c < 26; ++c) {
        float cx = keys[2 * c], cy = keys[2 * c + 1];
        if (!std::isfinite(cx) || !std::isfinite(cy)) continue;
        if (std::hypot(cx - s.x, cy - s.y) < 1.15f * kw) starts.push_back(c);
        if (std::hypot(cx - e.x, cy - e.y) < 1.4f * kw) ends.push_back(c);
    }
    if (starts.empty() || ends.empty()) {
        // never leave the window empty: take the nearest key
        float bs = 1e30f, be = 1e30f;
        int cs = -1, ce = -1;
        for (int c = 0; c < 26; ++c) {
            float cx = keys[2 * c], cy = keys[2 * c + 1];
            if (!std::isfinite(cx) || !std::isfinite(cy)) continue;
            float ds = std::hypot(cx - s.x, cy - s.y), de = std::hypot(cx - e.x, cy - e.y);
            if (ds < bs) { bs = ds; cs = c; }
            if (de < be) { be = de; ce = c; }
        }
        if (starts.empty() && cs >= 0) starts.push_back(cs);
        if (ends.empty() && ce >= 0) ends.push_back(ce);
    }
    const Lex *lex;
    {
        std::lock_guard<std::mutex> g(g_mutex);
        lex = kind == 0 ? &g_en : &g_py;
        if (!lex->ready) return out;
    }
    std::vector<Cand> cands;
    std::vector<P> ideal;
    for (int a: starts) {
        for (int b: ends) {
            for (uint32_t idx: lex->bucket[a][b]) {
                const std::string &w = lex->words[idx];
                ideal.clear();
                bool ok = true;
                for (char ch: w) {
                    int c = ch - 'a';
                    float cx = keys[2 * c], cy = keys[2 * c + 1];
                    if (!std::isfinite(cx) || !std::isfinite(cy)) {
                        ok = false;
                        break;
                    }
                    if (!ideal.empty() && ideal.back().x == cx && ideal.back().y == cy) continue;
                    ideal.push_back({cx, cy});
                }
                if (!ok || ideal.size() < 2) continue;
                float lw = pathLen(ideal);
                if (lw < 0.35f * L || lw > 2.8f * L) continue;
                std::vector<P> ri = resample(ideal, N);
                float sum = 0;
                for (int k = 0; k < N; ++k) sum += std::hypot(user[k].x - ri[k].x, user[k].y - ri[k].y);
                float d = sum / (float) N / kw;
                if (d > 1.6f) continue;
                // the finger touching down / lifting is the most reliable evidence: anchor on it
                float ds = std::hypot(keys[2 * a] - s.x, keys[2 * a + 1] - s.y) / kw;
                float de = std::hypot(keys[2 * b] - e.x, keys[2 * b + 1] - e.y) / kw;
                // every letter of the word should be visited by the path ...
                float cov = 0;
                for (const P &v: ideal) {
                    float best = 1e30f;
                    for (const P &u: user) best = std::min(best, std::hypot(u.x - v.x, u.y - v.y));
                    float cd = best / kw;
                    if (cd > 0.55f) cov += (cd - 0.55f) * (cd - 0.55f);
                }
                cov /= (float) ideal.size();
                // ... and every sharp turn of the path should sit on a letter of the word
                float tp = 0;
                for (const P &t: turns) {
                    float best = 1e30f;
                    for (const P &v: ideal) best = std::min(best, std::hypot(t.x - v.x, t.y - v.y));
                    float td = best / kw;
                    if (td > 0.7f) tp += (td - 0.7f) * (td - 0.7f);
                }
                if (!turns.empty()) tp /= (float) turns.size();
                cands.push_back({d + 0.6f * ds + 0.3f * de + 1.2f * cov + 0.8f * tp, idx});
            }
        }
    }
    std::sort(cands.begin(), cands.end(), [](const Cand &x, const Cand &y) { return x.g < y.g; });
    struct Scored {
        float score;
        float g;
        std::string w;
    };
    std::vector<Scored> sc;
    if (kind == 0) {
        size_t top = std::min<size_t>(cands.size(), 40);
        for (size_t i = 0; i < top; ++i)
            sc.push_back({-(cands[i].g + 0.08f * std::log10(1.f + (float) cands[i].idx)), cands[i].g,
                          lex->words[cands[i].idx]});
    } else {
        size_t top = std::min<size_t>(cands.size(), 12);
        std::lock_guard<std::mutex> q(g_queryMutex);
        auto *ime = queryIme();
        for (size_t i = 0; i < top; ++i) {
            const std::string &w = lex->words[cands[i].idx];
            float quality = -10.f;
            if (ime) {
                libime::PinyinContext ctx(ime);
                ctx.type(w);
                const auto &c = ctx.candidates();
                if (!c.empty()) {
                    std::string t = c[0].toString();
                    size_t chars = 0;
                    for (unsigned char ch: t) {
                        if ((ch & 0xC0) != 0x80) ++chars;
                    }
                    if (chars == 0) chars = 1;
                    quality = c[0].score() / (float) chars;
                }
            }
            sc.push_back({quality - 3.5f * cands[i].g, cands[i].g, w});
        }
    }
    std::sort(sc.begin(), sc.end(), [](const Scored &x, const Scored &y) { return x.score > y.score; });
    for (size_t i = 0; i < sc.size() && (int) i < maxResults; ++i)
        out.push_back(sc[i].w + "\t" + std::to_string(sc[i].g));
    return out;
}
} // namespace glide

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_core_PinyinNative_glideSetEnglish(JNIEnv *env, jclass clazz, jstring words) {
    const char *chars = env->GetStringUTFChars(words, nullptr);
    std::string all(chars ? chars : "");
    if (chars) env->ReleaseStringUTFChars(words, chars);
    glide::Lex tmp;
    std::istringstream ss(all);
    std::string line;
    while (std::getline(ss, line)) {
        while (!line.empty() && (line.back() == '\r' || line.back() == ' ')) line.pop_back();
        glide::lexAdd(tmp, line);
    }
    tmp.ready = true;
    std::lock_guard<std::mutex> g(glide::g_mutex);
    glide::g_en = std::move(tmp);
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_org_fcitx_fcitx5_android_core_PinyinNative_glideBuildPinyin(JNIEnv *env, jclass clazz, jstring tmpPath) {
    {
        std::lock_guard<std::mutex> g(glide::g_mutex);
        if (glide::g_py.ready) return JNI_TRUE;
    }
    const char *pc = env->GetStringUTFChars(tmpPath, nullptr);
    std::string path(pc ? pc : "");
    if (pc) env->ReleaseStringUTFChars(tmpPath, pc);
    try {
        std::lock_guard<std::mutex> q(g_queryMutex);
        auto *ime = queryIme();
        if (!ime) return JNI_FALSE;
        {
            std::ofstream out(path, std::ios::out | std::ios::binary);
            ime->dict()->save(libime::PinyinDictionary::SystemDict, out, libime::PinyinDictFormat::Text);
        }
        std::unordered_set<std::string> seen;
        {
            std::ifstream in(path);
            std::string line;
            while (std::getline(in, line)) {
                size_t sp = line.find_first_of(" \t");
                if (sp == std::string::npos || line[0] == '"') continue;
                size_t p2 = line.find_first_not_of(" \t", sp);
                if (p2 == std::string::npos) continue;
                size_t e2 = line.find_first_of(" \t", p2);
                std::string py = line.substr(p2, e2 == std::string::npos ? std::string::npos : e2 - p2);
                int syl = 1;
                std::string letters;
                bool ok = true;
                for (size_t i = 0; i < py.size(); ++i) {
                    char c = py[i];
                    if (c == '\'') {
                        ++syl;
                    } else if (c >= 'a' && c <= 'z') {
                        letters.push_back(c);
                    } else {
                        ok = false;
                        break;
                    }
                }
                if (!ok || letters.size() < 2 || syl > 4) continue;
                seen.insert(letters);
            }
        }
        std::remove(path.c_str());
        glide::Lex tmp;
        for (const auto &w: seen) glide::lexAdd(tmp, w);
        tmp.ready = true;
        std::lock_guard<std::mutex> g(glide::g_mutex);
        glide::g_py = std::move(tmp);
        return JNI_TRUE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fcitx_fcitx5_android_core_PinyinNative_glideDecode(JNIEnv *env, jclass clazz, jint kind,
                                                           jfloatArray ptsArr, jfloatArray keysArr,
                                                           jint maxResults) {
    std::vector<std::string> results;
    try {
        jsize n = env->GetArrayLength(ptsArr);
        std::vector<float> pts(n);
        env->GetFloatArrayRegion(ptsArr, 0, n, pts.data());
        jsize m = env->GetArrayLength(keysArr);
        std::vector<float> keys(m);
        env->GetFloatArrayRegion(keysArr, 0, m, keys.data());
        results = glide::decodeImpl(kind, pts, keys, maxResults);
    } catch (...) {
    }
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray((jsize) results.size(), strCls, nullptr);
    for (size_t i = 0; i < results.size(); ++i) {
        env->SetObjectArrayElement(arr, (jsize) i, env->NewStringUTF(results[i].c_str()));
    }
    return arr;
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_data_pinyin_PinyinDictManager_pinyinDictConv(JNIEnv *env, jclass clazz, jstring src, jstring dest, jboolean mode) {
    using namespace libime;
    PinyinDictionary dict;
    try {
        dict.load(PinyinDictionary::SystemDict, *CString(env, src),
                  mode == JNI_TRUE ? PinyinDictFormat::Binary : PinyinDictFormat::Text);
        std::ofstream out;
        out.open(*CString(env, dest), std::ios::out | std::ios::binary);
        dict.save(PinyinDictionary::SystemDict, out,
                  mode == JNI_TRUE ? PinyinDictFormat::Text : PinyinDictFormat::Binary);
    } catch (const std::exception &e) {
        throwJavaException(env, e.what());
    }
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_data_table_TableManager_tableDictConv(JNIEnv *env, jclass clazz, jstring src, jstring dest, jboolean mode) {
    using namespace libime;
    TableBasedDictionary dict;
    try {
        dict.load(*CString(env, src), mode == JNI_TRUE ? TableFormat::Binary : TableFormat::Text);
        std::ofstream out;
        out.open(*CString(env, dest), std::ios::out | std::ios::binary);
        dict.save(out, mode == JNI_TRUE ? TableFormat::Text : TableFormat::Binary);
    } catch (const std::exception &e) {
        throwJavaException(env, e.what());
    }
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_org_fcitx_fcitx5_android_data_table_TableManager_checkTableDictFormat(JNIEnv *env, jclass clazz, jstring src, jboolean user) {
    using namespace libime;
    TableBasedDictionary dict;
    try {
        if (user == JNI_TRUE) {
            dict.loadUser(CString(env, src), TableFormat::Binary);
        } else {
            dict.load(*CString(env, src), TableFormat::Binary);
        }
    } catch (const std::exception &e) {
        throwJavaException(env, e.what());
    }
    return JNI_TRUE;
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_org_fcitx_fcitx5_android_data_pinyin_CustomPhraseManager_load(JNIEnv *env, jclass clazz) {
    auto fp = fcitx::StandardPaths::global().open(fcitx::StandardPathsType::PkgData, "pinyin/customphrase");
    if (fp.fd() < 0) {
        FCITX_INFO() << "cannot open pinyin/customphrase";
        return nullptr;
    }
    boost::iostreams::stream_buffer<boost::iostreams::file_descriptor_source>
            buffer(fp.fd(), boost::iostreams::file_descriptor_flags::never_close_handle);
    std::istream in(&buffer);
    fcitx::CustomPhraseDict dict;
    dict.load(in, true);
    int size = 0;
    dict.foreach([&](const std::string &key, std::vector<fcitx::CustomPhrase> &items) {
        FCITX_UNUSED(key);
        size += static_cast<int>(items.size());
    });
    int i = 0;
    jobjectArray array = env->NewObjectArray(size, GlobalRef->PinyinCustomPhrase, nullptr);
    dict.foreach([&](const std::string &key, std::vector<fcitx::CustomPhrase> &items) {
        for (const auto &item: items) {
            env->SetObjectArrayElement(array, i++,
                                       JRef(env, env->NewObject(GlobalRef->PinyinCustomPhrase, GlobalRef->PinyinCustomPhraseInit,
                                                                *JString(env, key),
                                                                item.order(),
                                                                *JString(env, item.value())
                                            )
                                       )
            );
        }
    });
    return array;
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_data_pinyin_CustomPhraseManager_save(JNIEnv *env, jclass clazz, jobjectArray items) {
    fcitx::CustomPhraseDict dict;
    const int size = env->GetArrayLength(items);
    for (int i = 0; i < size; i++) {
        auto phrase = JRef(env, env->GetObjectArrayElement(items, i));
        auto phraseKey = JRef<jstring>(env, env->GetObjectField(phrase, GlobalRef->PinyinCustomPhraseKey));
        auto phraseOrder = env->GetIntField(phrase, GlobalRef->PinyinCustomPhraseOrder);
        auto phraseValue = JRef<jstring>(env, env->GetObjectField(phrase, GlobalRef->PinyinCustomPhraseValue));
        dict.addPhrase(*CString(env, phraseKey),
                       *CString(env, phraseValue),
                       static_cast<int>(phraseOrder));
    }
    fcitx::StandardPaths::global().safeSave(
            fcitx::StandardPathsType::PkgData, "pinyin/customphrase",
            [&](int fd) {
                boost::iostreams::stream_buffer<boost::iostreams::file_descriptor_sink>
                        buffer(fd, boost::iostreams::file_descriptor_flags::never_close_handle);
                std::ostream out(&buffer);
                dict.save(out);
                return true;
            });
}

extern "C"
JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_utils_Ini_readFromIni(JNIEnv *env, jclass clazz, jstring src) {
    fcitx::RawConfig config;
    FILE *fp = std::fopen(*CString(env, src), "rb");
    if (!fp) {
        return nullptr;
    }
    fcitx::readFromIni(config, fp);
    std::fclose(fp);
    return fcitxRawConfigToJObject(env, config);
}

extern "C"
JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_utils_Ini_writeAsIni(JNIEnv *env, jclass clazz, jstring dest, jobject value) {
    FILE *fp = std::fopen(*CString(env, dest), "wb");
    if (!fp) {
        throwJavaException(env, "Unable to open file");
        return;
    }
    auto config = jobjectToRawConfig(env, value);
    fcitx::writeAsIni(config, fp);
    std::fclose(fp);
}

#pragma GCC diagnostic pop
