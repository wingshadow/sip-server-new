package com.example.sip.core.signal.route;

import com.example.sip.core.config.SipServerProperties;
import com.example.sip.core.media.MediaEngine;
import com.example.sip.core.model.SipMessage;
import com.example.sip.core.protocol.sip.SipDigestAuth;
import com.example.sip.core.signal.registry.DeviceRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.socket.DatagramPacket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 信令处理器单测（E1 ②）：锁住"设备报文 → 响应/注册表"与"handler ↔ MediaEngine"两条契约。
 *
 * <p>这些用例是 K2 的保护网：引擎实现换掉、handler 依赖改变时，只要契约破了这里先红，
 * 不必等真机点播失败。
 *
 * <p>不启 Netty：{@link ChannelHandlerContext} 与 {@link Channel} 用 Mockito 桩，
 * 捕获 {@code writeAndFlush(DatagramPacket)} 的载荷即可断言实际回给设备的报文。
 */
class SignalHandlerTest {

    private static final String DEVICE_ID = "34020000001320000001";
    private static final String PASSWORD = "12345678";
    private static final Pattern NONCE_PATTERN = Pattern.compile("nonce=\"([^\"]+)\"");

    private final InetSocketAddress sender = new InetSocketAddress("127.0.0.1", 5060);

    private SipServerProperties props;
    private DeviceRegistry registry;
    private Channel channel;
    private ChannelHandlerContext ctx;

    @BeforeEach
    void setUp() {
        props = new SipServerProperties();
        props.setPassword(PASSWORD);
        registry = new DeviceRegistry(props);

        channel = mock(Channel.class);
        when(channel.isActive()).thenReturn(true);
        ChannelFuture future = mock(ChannelFuture.class);
        when(channel.writeAndFlush(any())).thenReturn(future);
        when(future.addListener(any())).thenReturn(future);

        ctx = mock(ChannelHandlerContext.class);
        when(ctx.channel()).thenReturn(channel);
    }

    /** 无 Authorization 的首次 REGISTER 必须回 401 挑战，且设备不得入册 */
    @Test
    void registerWithoutAuthorizationChallengesWith401() {
        new RegisterHandler(props, registry).handle(registerRequest(null), sender, ctx);

        String reply = lastReply();
        assertTrue(reply.startsWith("SIP/2.0 401"), reply);
        assertTrue(reply.contains("WWW-Authenticate"), reply);
        assertTrue(reply.contains("Digest "), reply);
        assertNull(registry.get(DEVICE_ID), "挑战阶段不应登记设备");
    }

    /** 完整两步注册：401 取 nonce → 正确摘要 → 200 OK 且设备入册（验证鉴权链路端到端） */
    @Test
    void registerWithValidDigestRegistersDevice() {
        RegisterHandler handler = new RegisterHandler(props, registry);
        handler.handle(registerRequest(null), sender, ctx);

        Matcher m = NONCE_PATTERN.matcher(lastReply());
        assertTrue(m.find(), "401 响应缺少 nonce");
        String nonce = m.group(1);

        String realm = props.getDomain();
        String uri = "sip:" + props.getId() + "@" + realm;
        String response = SipDigestAuth.response(
                SipDigestAuth.ha1(DEVICE_ID, realm, PASSWORD), nonce,
                SipDigestAuth.ha2("REGISTER", uri));
        String authorization = "Digest username=\"" + DEVICE_ID + "\", realm=\"" + realm
                + "\", nonce=\"" + nonce + "\", uri=\"" + uri
                + "\", response=\"" + response + "\", algorithm=MD5";

        handler.handle(registerRequest(authorization), sender, ctx);

        String reply = lastReply();
        assertTrue(reply.startsWith("SIP/2.0 200"), reply);
        assertNotNull(registry.get(DEVICE_ID), "鉴权通过后设备应入册");
        assertEquals("127.0.0.1", registry.get(DEVICE_ID).getHost());
        assertEquals(5060, registry.get(DEVICE_ID).getPort());
    }

    /** BYE 认领规则：引擎有该 callId 才处理，否则交回路由器继续找别的 handler */
    @Test
    void byeIsClaimedOnlyWhenEngineOwnsSession() {
        MediaEngine engine = mock(MediaEngine.class);
        MediaSignalHandler handler = new MediaSignalHandler(props, engine);

        when(engine.hasSession("call-unknown")).thenReturn(false);
        assertFalse(handler.handleBye(message("BYE sip:x@y SIP/2.0", "call-unknown")));
        verify(engine, never()).handleDeviceBye(any());

        when(engine.hasSession("call-live")).thenReturn(true);
        assertTrue(handler.handleBye(message("BYE sip:x@y SIP/2.0", "call-live")));
        verify(engine).handleDeviceBye("call-live");
    }

    /** INVITE 的 SIP 响应必须原样转交引擎（K2 换实现后此约定不变） */
    @Test
    void inviteResponseIsForwardedToEngine() {
        MediaEngine engine = mock(MediaEngine.class);
        new MediaSignalHandler(props, engine)
                .handleResponse(message("SIP/2.0 200 OK", "call-1"));

        verify(engine).handleResponse(any(SipMessage.class));
    }

    private SipMessage registerRequest(String authorization) {
        StringBuilder sb = new StringBuilder();
        sb.append("REGISTER sip:").append(props.getId()).append("@127.0.0.1:5060 SIP/2.0\r\n");
        sb.append("Via: SIP/2.0/UDP 127.0.0.1:5060;rport;branch=z9hG4bK-test\r\n");
        sb.append("From: <sip:").append(DEVICE_ID).append("@").append(props.getDomain())
                .append(">;tag=t1\r\n");
        sb.append("To: <sip:").append(DEVICE_ID).append("@").append(props.getDomain()).append(">\r\n");
        sb.append("Call-ID: call-register\r\n");
        sb.append("CSeq: 1 REGISTER\r\n");
        sb.append("Contact: <sip:").append(DEVICE_ID).append("@127.0.0.1:5060>\r\n");
        sb.append("Expires: 3600\r\n");
        if (authorization != null) {
            sb.append("Authorization: ").append(authorization).append("\r\n");
        }
        sb.append("Content-Length: 0\r\n\r\n");
        return SipMessage.parse(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    private SipMessage message(String startLine, String callId) {
        return SipMessage.parse((startLine + "\r\nCall-ID: " + callId
                + "\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
    }

    /** 取最后一次回写给设备的报文（SipResponder 固定写 DatagramPacket） */
    private String lastReply() {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(channel, atLeastOnce()).writeAndFlush(captor.capture());
        Object last = captor.getValue();
        assertTrue(last instanceof DatagramPacket, "回写载荷应为 DatagramPacket，实际 " + last);
        ByteBuf content = ((DatagramPacket) last).content();
        return content.toString(StandardCharsets.ISO_8859_1);
    }
}
