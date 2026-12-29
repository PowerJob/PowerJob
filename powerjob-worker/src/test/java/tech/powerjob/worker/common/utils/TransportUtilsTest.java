package tech.powerjob.worker.common.utils;

import org.junit.jupiter.api.Test;
import tech.powerjob.common.PowerSerializable;
import tech.powerjob.remote.framework.base.URL;
import tech.powerjob.remote.framework.transporter.Protocol;
import tech.powerjob.remote.framework.transporter.Transporter;
import tech.powerjob.worker.common.WorkerRuntime;
import tech.powerjob.worker.pojo.request.ProcessorReportTaskStatusReq;

import java.util.concurrent.CompletionStage;

import static org.junit.jupiter.api.Assertions.*;

/**
 * @author Echo009
 * @since 2026/12/29
 */
class TransportUtilsTest {

    /**
     * The caller only keeps the result and reports it again if it's told that this has failed. GitHub#1075
     */
    @Test
    void resultIsNotReportedIfAnErrorIsThrown() {
        WorkerRuntime runtime = new WorkerRuntime();
        runtime.setTransporter(new Transporter() {
            @Override
            public Protocol getProtocol() {
                throw new UnsupportedOperationException();
            }

            @Override
            public void tell(URL url, PowerSerializable request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public <T> CompletionStage<T> ask(URL url, PowerSerializable request, Class<T> clz) {
                throw new NoClassDefFoundError("com/example/Missing");
            }
        });

        assertFalse(TransportUtils.reliablePtReportTask(new ProcessorReportTaskStatusReq(), "127.0.0.1:27777", runtime));
    }
}
