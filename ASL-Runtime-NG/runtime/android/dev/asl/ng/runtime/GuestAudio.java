package dev.asl.ng.runtime;

import java.io.IOException;
import java.util.LinkedHashMap;

/** 音频桥由调用方提供。NG 只处理客体套接字和动态加载器的搜索路径。 */
public final class GuestAudio {
    private GuestAudio() {}

    /** 在所选用户的终端里接入音频，保持原有身份、家目录和其他桥接参数。 */
    public static LinuxSpace.Launch terminal(LinuxSpace space, String endpoint) throws IOException {
        var login = new SpaceAccounts(space).launch();
        var env = new LinkedHashMap<String, String>();
        for (String pair : login.environment()) {
            int split = pair.indexOf('=');
            env.put(pair.substring(0, split), pair.substring(split + 1));
        }
        env.put("PULSE_SERVER", endpoint);
        LinuxSpace.mapAudioEndpoint(env);
        return new LinuxSpace.Launch(login.executable(), login.cwd(), login.arguments(),
                env.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).toArray(String[]::new));
    }
}
