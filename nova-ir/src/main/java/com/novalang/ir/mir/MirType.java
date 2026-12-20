package com.novalang.ir.mir;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * MIR 类型，直接映射 JVM 类型系统，并保留泛型实参与动态/通配符元信息用于跨组签名元数据。
 */
public class MirType {

    public enum Kind {
        INT, LONG, FLOAT, DOUBLE, BOOLEAN, CHAR, VOID, OBJECT, ARRAY
    }

    private final Kind kind;
    private final String className;     // OBJECT 时使用（JVM 内部名）
    private final MirType elementType;  // ARRAY 时使用
    private final boolean nullable;
    private final List<MirType> typeArgs;
    private final boolean wildcard;
    private final boolean dynamic;

    private MirType(Kind kind, String className, MirType elementType, boolean nullable) {
        this(kind, className, elementType, nullable, Collections.<MirType>emptyList(), false, false);
    }

    private MirType(Kind kind, String className, MirType elementType, boolean nullable,
                    List<MirType> typeArgs, boolean wildcard, boolean dynamic) {
        this.kind = kind;
        this.className = className;
        this.elementType = elementType;
        this.nullable = nullable;
        if (typeArgs == null || typeArgs.isEmpty()) {
            this.typeArgs = Collections.emptyList();
        } else {
            this.typeArgs = Collections.unmodifiableList(new ArrayList<MirType>(typeArgs));
        }
        this.wildcard = wildcard;
        this.dynamic = dynamic;
    }

    public static MirType ofInt()     { return new MirType(Kind.INT, null, null, false); }
    public static MirType ofLong()    { return new MirType(Kind.LONG, null, null, false); }
    public static MirType ofFloat()   { return new MirType(Kind.FLOAT, null, null, false); }
    public static MirType ofDouble()  { return new MirType(Kind.DOUBLE, null, null, false); }
    public static MirType ofBoolean() { return new MirType(Kind.BOOLEAN, null, null, false); }
    public static MirType ofChar()    { return new MirType(Kind.CHAR, null, null, false); }
    public static MirType ofVoid()    { return new MirType(Kind.VOID, null, null, false); }

    public static MirType ofObject(String className) {
        return new MirType(Kind.OBJECT, className, null, false);
    }

    public static MirType ofObject(String className, boolean nullable) {
        return new MirType(Kind.OBJECT, className, null, nullable);
    }

    public static MirType ofObject(String className, boolean nullable, List<MirType> typeArgs) {
        return new MirType(Kind.OBJECT, className, null, nullable, typeArgs, false, false);
    }

    public static MirType ofDynamic(boolean nullable) {
        return new MirType(Kind.OBJECT, "java/lang/Object", null, nullable,
                Collections.<MirType>emptyList(), false, true);
    }

    public static MirType ofWildcard() {
        return new MirType(Kind.OBJECT, "java/lang/Object", null, false,
                Collections.<MirType>emptyList(), true, false);
    }

    public static MirType ofArray(MirType elementType) {
        return new MirType(Kind.ARRAY, null, elementType, false);
    }

    public Kind getKind() { return kind; }
    public String getClassName() { return className; }
    public MirType getElementType() { return elementType; }
    public boolean isNullable() { return nullable; }
    public List<MirType> getTypeArgs() { return typeArgs; }
    public boolean isWildcard() { return wildcard; }
    public boolean isDynamic() { return dynamic; }

    public boolean isPrimitive() {
        switch (kind) {
            case INT: case LONG: case FLOAT: case DOUBLE: case BOOLEAN: case CHAR: return true;
            default: return false;
        }
    }

    /**
     * 返回保留泛型实参、通配符、动态标记与可空性的递归签名，供跨编译组元数据注解使用。
     */
    public String getSignature() {
        if (wildcard) {
            return "*";
        }
        if (dynamic) {
            return nullable ? "~?" : "~";
        }
        StringBuilder sb = new StringBuilder();
        switch (kind) {
            case INT:     sb.append('I'); break;
            case LONG:    sb.append('J'); break;
            case FLOAT:   sb.append('F'); break;
            case DOUBLE:  sb.append('D'); break;
            case BOOLEAN: sb.append('Z'); break;
            case CHAR:    sb.append('C'); break;
            case VOID:    sb.append('V'); break;
            case ARRAY:
                sb.append('[');
                sb.append(elementType != null ? elementType.getSignature() : "Ljava/lang/Object;");
                break;
            case OBJECT:
                sb.append('L').append(className);
                if (!typeArgs.isEmpty()) {
                    sb.append('<');
                    for (MirType typeArg : typeArgs) {
                        sb.append(typeArg != null ? typeArg.getSignature() : "*");
                    }
                    sb.append('>');
                }
                sb.append(';');
                break;
            default:
                sb.append("Ljava/lang/Object;");
                break;
        }
        if (nullable && kind != Kind.VOID) {
            sb.append('?');
        }
        return sb.toString();
    }

    /**
     * 返回装箱后的字段描述符。
     * 原始类型 → 包装类描述符（因为值全部装箱为对象引用）。
     * 引用类型 → 原样。
     */
    public String getFieldDescriptor() {
        switch (kind) {
            case INT:     return "Ljava/lang/Integer;";
            case LONG:    return "Ljava/lang/Long;";
            case FLOAT:   return "Ljava/lang/Float;";
            case DOUBLE:  return "Ljava/lang/Double;";
            case BOOLEAN: return "Ljava/lang/Boolean;";
            case CHAR:    return "Ljava/lang/Character;";
            case OBJECT:  return "L" + className + ";";
            case ARRAY:   return "[" + elementType.getDescriptor();
            default:      return "Ljava/lang/Object;";
        }
    }

    /**
     * 返回 JVM 类型描述符。
     */
    public String getDescriptor() {
        switch (kind) {
            case INT:     return "I";
            case LONG:    return "J";
            case FLOAT:   return "F";
            case DOUBLE:  return "D";
            case BOOLEAN: return "Z";
            case CHAR:    return "C";
            case VOID:    return "V";
            case OBJECT:  return "L" + className + ";";
            case ARRAY:   return "[" + elementType.getDescriptor();
            default: return "Ljava/lang/Object;";
        }
    }

    @Override
    public String toString() {
        switch (kind) {
            case OBJECT: return className;
            case ARRAY: return elementType + "[]";
            default: return kind.name().toLowerCase();
        }
    }
}
