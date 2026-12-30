// OpenWrt 无 procd 的独立空间，仅在显式启动 LuCI 时提供只读板卡信息。
// 主机名来自 UCI 或实际 uname，不注册重启、刷写、网络控制等系统操作。
'use strict';
import { uname } from 'luci.core';
import { cursor } from 'uci';
const methods = {
    board: {
        call: function() {
            const host = uname();
            const cfg = cursor();
            return { hostname: cfg.get_first('system', 'system', 'hostname') || host.nodename,
                     kernel: host.release, system: host.machine };
        }
    }
};
return { system: methods };
