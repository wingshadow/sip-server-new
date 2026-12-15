package com.example.sip.core.media;

import com.example.sip.core.model.SipMessage;

/**
 * 媒体引擎唯一 SPI（见 {@code KERNEL-DESIGN.md} §3.3 / AD-2）。
 *
 * <p><b>K1 阶段只声明信令路由实际用到的方法</b>（INVITE 响应、设备 BYE、会话存在性）：
 * 先让依赖倒置成立，宽接口（{@code start / startForward / openVoice}）在 K2
 * 随 local / zlm 两个实现一起生长。这样 K1 的 diff 只包含类型替换，
 * 不产生未被调用的方法与 DTO 转换——满足"行为零变化、可随时回滚"。
 *
 * <p>当前唯一实现：{@code service.media.MediaService}（按 {@code sip.media.mode}
 * 在 local / zlm 间分派，K2 再拆为两个独立引擎）。
 */
public interface MediaEngine {

    /** 引擎名：{@code local} | {@code zlm}（日志与健康检查用） */
    String name();

    /** 引擎当前是否可用（K1 恒真；K2 起 zlm 探测 API、local 探测 ffmpeg） */
    boolean available();

    /** INVITE 的 SIP 响应：200 OK 完成协商，4xx-6xx 失败清理 */
    void handleResponse(SipMessage msg);

    /** 该 callId 是否属于本引擎的媒体会话 */
    boolean hasSession(String callId);

    /** 设备 BYE：结束会话并释放端口 / 进程资源 */
    void handleDeviceBye(String callId);
}
