package secreate.app;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

class ModuleBoundariesTest {

    @Test
    void modulesRespectEachOthersBoundaries() {
        ApplicationModules.of(Application.class).verify();
    }
}
