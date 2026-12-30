package com.eda.domain.model;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static com.eda.domain.model.CanonicalTypedValue.Type.*;

class CanonicalTypedValueTest {
    private CanonicalTypedValue v(CanonicalTypedValue.Type t,Object value){return new CanonicalTypedValue(t,value);}

    @Test
    void typedNullDecimalAndOrderingAreDeterministic(){
        assertNotEquals(v(NULL,null).digest(),v(MISSING,null).digest());
        assertNotEquals(v(STRING,"1").digest(),v(INTEGER,"1").digest());
        assertEquals(v(DECIMAL,"1.0").digest(),v(DECIMAL,"1.00").digest());
        assertEquals(v(DATETIME,"2026-01-01T08:00:00+08:00").digest(),v(DATETIME,"2026-01-01T00:00:00Z").digest());
        var a=v(STRING,"a");var b=v(STRING,"b");
        assertNotEquals(v(ARRAY,List.of(a,b)).digest(),v(ARRAY,List.of(b,a)).digest());
        assertEquals(v(SET,List.of(a,b,a)).digest(),v(SET,List.of(b,a)).digest());
        assertEquals(v(OBJECT,Map.of("x",v(MISSING,null))).digest(),v(OBJECT,Map.of()).digest());
        assertNotEquals(v(OBJECT,Map.of("x",v(NULL,null))).digest(),v(OBJECT,Map.of()).digest());
        assertThrows(IllegalArgumentException.class,()->v(DECIMAL,0.1d));
    }
    @Test
    void depthAggregateBytesAndNumericTextAreBoundedBeforeHashing(){
        CanonicalTypedValue next=v(STRING,"x");
        for(int i=1;i<64;i++) next=v(ARRAY,List.of(next));
        var deepest=next;
        assertThrows(IllegalArgumentException.class,()->v(ARRAY,List.of(deepest)));
        var shared=v(STRING,"x".repeat(1024));
        assertThrows(IllegalArgumentException.class,()->v(ARRAY,java.util.Collections.nCopies(500,shared)));
        assertThrows(IllegalArgumentException.class,()->v(STRING,"x".repeat(300000)));
        assertThrows(IllegalArgumentException.class,()->v(INTEGER,"9".repeat(20000)));
        assertThrows(IllegalArgumentException.class,()->v(DECIMAL,"1e100000"));
    }
}
