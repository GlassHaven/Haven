# Native symbols use the class and method names; the JNI result holds the peer endpoint.
-keep class sh.haven.core.zerotier.JniZeroTier { native <methods>; }
-keep class sh.haven.core.zerotier.PeerResult { <init>(int,java.lang.String,int); }
