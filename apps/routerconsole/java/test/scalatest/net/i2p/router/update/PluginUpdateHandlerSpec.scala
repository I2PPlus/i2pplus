package net.i2p.router.update

import org.mockito.Mockito.when
import org.scalatest.FunSpec
import org.scalatestplus.mockito.MockitoSugar

import java.io.File
import java.util.ArrayList
import java.util.Properties

import net.i2p.I2PAppContext
import net.i2p.router.RouterContext
import net.i2p.update.UpdateMethod
import net.i2p.update.UpdateType

/**
 * @author str4d
 */
class PluginUpdateHandlerSpec extends FunSpec with CheckerBehaviors with UpdaterBehaviors with MockitoSugar {
    def pluginUpdateHandler = {
        val mockCtx = mock[RouterContext]
        val mockMgr = mock[ConsoleUpdateManager]
        // The handler asks the context for a Log in its constructor, and a plain mock
        // answers logManager() with null - the NPE aborts the whole suite. LogManager's
        // getLog() is final, so it cannot be stubbed either; give the mock a manager
        // from a real app context on a scratch base, as the junit tests do.
        val props = new Properties
        val scratch = new File(System.getProperty("java.io.tmpdir"), "test-i2p/scala-spec")
        props.setProperty("i2p.dir.base", scratch.getAbsolutePath)
        when(mockCtx.logManager).thenReturn(new I2PAppContext(props).logManager)
        val puh = new PluginUpdateHandler(mockCtx, mockMgr)
        puh
    }

    def validTypes = {
        val vt = new ArrayList[UpdateType]
        vt.add(UpdateType.ROUTER_UNSIGNED)
        vt
    }

    def validMethods = {
        val vm = new ArrayList[UpdateMethod]
        vm.add(UpdateMethod.HTTP)
        vm
    }

    describe("A PluginUpdateHandler") {
        it should behave like checker(pluginUpdateHandler)

        it should behave like updater(pluginUpdateHandler, validTypes, validMethods)
    }
}
