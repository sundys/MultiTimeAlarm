# 应用自带的 R8 规则（release 已开启 minify + shrinkResources）
#
# 保留源文件名与行号：混淆后线上崩溃栈仍是「类名:行号」，配合 mapping.txt 才定位得到。
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Room：数据库实现类（AppDatabase_Impl）由 Room 按「类名 + _Impl」反射加载，
# 一旦被重命名或裁剪，运行时会抛 "Cannot find implementation"。room-runtime 自带
# consumer 规则，这里再显式写一份，避免依赖版本变化后规则失效。
-keep class * extends androidx.room.RoomDatabase { <init>(); }
-dontwarn androidx.room.paging.**

# 枚举通过 name() / valueOf() 做持久化（备份 JSON、Room 类型转换器），
# 必须保留这两个入口，否则 R8 的枚举优化可能改变取值。
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 注解与泛型签名：Compose/Room 依赖它们做校验，丢失后部分 ROM 上会异常。
-keepattributes *Annotation*,InnerClasses,EnclosingMethod,Signature
