package local.rain.nativeapp

import org.junit.Assert.*
import org.junit.Test

class AppScopeTest {
    private val self="local.rain.nativeapp"
    private val a=AppIdentity("com.example.A",11001,1640000000123,"a".repeat(64))
    private val b=a.copy(id="com.example.b",uid=11002)
    private fun checkList(scope:AppScope):Pair<List<String>,List<String>> {
        val add=mutableListOf<String>()
        val remove=mutableListOf<String>()
        scope.bind(self,false,listOf(a,b).associateBy{it.id}::get,{add.add(it)},{remove.add(it)})
        return add to remove
    }
    @Test fun defaultsAndExclusiveLists(){
        assertEquals(emptyList<String>() to listOf(self),checkList(AppScope()))
        assertEquals(listOf(a.id,b.id) to emptyList<String>(),checkList(AppScope(AppMode.ONLY,listOf(a,b))))
        assertEquals(emptyList<String>() to listOf(self,b.id),checkList(AppScope(AppMode.EXCEPT,listOf(b))))
        for(mode in listOf(AppMode.ONLY,AppMode.EXCEPT)){
            assertThrows(IllegalArgumentException::class.java){AppScope(mode)}
            assertThrows(IllegalArgumentException::class.java){AppScope(mode,listOf(a,a))}
            assertThrows(IllegalArgumentException::class.java){AppScope(mode,listOf(a,b.copy(uid=a.uid)))}
        }
        assertThrows(IllegalArgumentException::class.java){AppScope(AppMode.ALL,listOf(a))}
    }
    @Test fun unknownOrChangedIdentityNeverAppliesAPartialList(){
        for(mode in listOf(AppMode.ONLY,AppMode.EXCEPT)){
            val scope=AppScope(mode,listOf(a,b))
            var calls=0
            val write:(String)->Unit={calls++}
            for(changed in listOf(null,b.copy(id="com.Example.b"),b.copy(uid=11003),b.copy(installed=b.installed+1),b.copy(signer="b".repeat(64)))){
                val find:(String)->AppIdentity?={if(it==a.id)a else changed}
                assertEquals(listOf(b),scope.invalid(find))
                assertThrows(ImportFailure::class.java){scope.verify(self,false,find)}
                assertThrows(ImportFailure::class.java){scope.bind(self,false,find,write,write)}
                assertEquals(0,calls)
            }
            val find=listOf(a,b).associateBy{it.id}::get
            assertThrows(ImportFailure::class.java){scope.bind(self,true,find,write,write)}
            assertThrows(ImportFailure::class.java){scope.bind(b.id,false,find,write,write)}
            assertEquals(0,calls)
        }
    }
    @Test fun serializedSettingsAreBoundedAndStrict(){
        val list=List(513){a.copy(id="com.example.app$it",uid=12000+it)}
        val scope=AppScope(AppMode.ONLY,list.take(512))
        assertEquals(scope,AppScope.read(scope.encode()))
        assertEquals(AppScope(),AppScope.read(AppScope().encode()))
        assertThrows(IllegalArgumentException::class.java){AppScope(AppMode.EXCEPT,list)}
        for(id in listOf("","x","broken.",".start","a.1","test..app","not a.name","com.exa*mple","a.字","com.a\n","app."+"x".repeat(252)))
            assertThrows(IllegalArgumentException::class.java){a.copy(id=id)}
        for(text in listOf("[]","[0,\"ALL\",[]]","[1,\"ONLY\",[]]","[1,\"UNKNOWN\",[]]","[1,\"ALL\",[],1]",scope.encode().dropLast(1)))
            assertTrue(runCatching{AppScope.read(text)}.isFailure)
    }
    @Test fun profilesAndSharedUidsAreNotSelectable(){
        for(same in listOf(true,false))for(shared in listOf(true,false))
        for(profile in listOf(true,false))for(enabled in listOf(true,false))
            assertEquals(!same && !shared && profile && enabled,
                userApp(a.uid,if(same)a.uid else b.uid,profile,shared,enabled))
        val old=AppScope(AppMode.ONLY,listOf(a))
        assertEquals(listOf(a),old.invalid{a.copy(installed=a.installed+1)})
        assertTrue(old.invalid{a}.isEmpty())
    }
}
