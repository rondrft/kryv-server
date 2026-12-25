package kryv.server.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class ConnectionsTest {
    @Test
    void oneNetworkCannotTakeThePlaceOfTheOthers() {
        Connections connections = new Connections(2);
        Connections.Place first = connections.take("2001:db8::1");
        Connections.Place second = connections.take("2001:db8::2");
        assertThatThrownBy(() -> connections.take("2001:db8::3")).isInstanceOf(ApiException.class);
        Connections.Place other = connections.take("192.0.2.1");
        first.close();
        Connections.Place third = connections.take("2001:db8::3");
        second.close();
        third.close();
        other.close();
        assertThat(connections.networks()).isZero();
    }
}
