package com.applauncher.console;

import com.applauncher.client.Hosts;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import org.apache.catalina.connector.Connector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

/**
 * 어느 주소에서 받을지 — <b>루프백은 늘</b>(런처의 상태 확인·종료 요청이 루프백으로 오고, 런처 PC 판정도 루프백이다), 그 밖은 {@code console.listen}.
 * {@code server.address} 대신 이것을 쓴다. {@code 0.0.0.0} 은 받되 경고한다 — VPN·다른 망의 인터페이스에도 열린다.
 */
@Component
class ListenConfig implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    private static final Logger log = LoggerFactory.getLogger(ListenConfig.class);

    private final ConsoleProperties props;

    ListenConfig(ConsoleProperties props) {
        this.props = props;
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        List<InetAddress> extra = new ArrayList<>();
        boolean any = false;
        for (String raw : props.getListen()) {
            if (raw == null || raw.isBlank()) continue;
            InetAddress a = Hosts.literal(raw).orElseThrow(() -> new IllegalStateException(
                    "console.listen must be IP addresses of this PC (names are not resolved): '" + raw.strip() + "'"));
            if (a.isAnyLocalAddress()) any = true;
            else if (!a.isLoopbackAddress() && !extra.contains(a)) extra.add(a);
        }
        if (any) {
            log.warn("console.listen has {} - the console answers on every network interface of this PC (VPN and other networks "
                    + "included). Requests outside console.allow are still refused, but block the port in the OS firewall too.",
                    props.getListen());
            factory.setAddress(null);
            return;
        }
        factory.setAddress(InetAddress.getLoopbackAddress());
        for (InetAddress a : extra) {
            Connector c = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
            c.setPort(factory.getPort());
            c.setProperty("address", a.getHostAddress());
            factory.addAdditionalConnectors(c);
        }
        if (!extra.isEmpty()) log.info("console listens on 127.0.0.1 and {}", extra.stream().map(InetAddress::getHostAddress).toList());
        else log.info("console listens on 127.0.0.1 only (set console.listen to this PC's LAN address to open it to the subnet)");
    }
}
