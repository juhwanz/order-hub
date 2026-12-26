package eai.local;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 따로 띄울 프로그램이 쓸 포트를 고른다. 포트 0으로 고르면 운영체제가 나가는 연결에도 나눠 주는 번호라,
 * 프로그램이 열기 전에 다른 연결이 가져갈 수 있다. 그 범위(macOS는 49152, Linux는 32768부터)보다 작은 번호를 쓴다.
 */
public final class FreePorts {

    private static final int FIRST = 20_000;
    private static final int COUNT = 10_000;

    // 여러 테스트 프로세스가 같은 번호부터 찾지 않게 한다.
    private static final AtomicInteger NEXT = new AtomicInteger(ThreadLocalRandom.current().nextInt(COUNT));

    private FreePorts() {
    }

    /** 부를 때마다 다른 번호를 돌려준다. */
    public static int next() {
        for (int i = 0; i < COUNT; i++) {
            int port = FIRST + Math.floorMod(NEXT.getAndIncrement(), COUNT);
            try (ServerSocket free = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
                return free.getLocalPort();
            } catch (IOException inUse) {
                // 다음 번호를 본다.
            }
        }
        throw new IllegalStateException("비어 있는 포트가 없습니다.");
    }
}
