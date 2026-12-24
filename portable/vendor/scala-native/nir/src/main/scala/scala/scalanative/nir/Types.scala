package scala.scalanative
package nir

import scala.annotation.nowarn
import scala.util.hashing.MurmurHash3

import util.{unreachable, unsupported}

sealed abstract class Type {
  self: Product =>
  override lazy val hashCode = MurmurHash3.productHash(self): @nowarn

  final def elemty(path: Seq[Val]): Type = (this, path) match {
    case (_, Seq()) =>
      this
    case (Type.StructValue(tys), Val.Int(idx) +: rest) =>
      tys(idx).elemty(rest)
    case (Type.ArrayValue(ty, n), idx +: rest) =>
      ty.elemty(rest)
    case _ =>
      unsupported(s"${this}.elemty($path)")
  }

  def =?=(other: Type) = Type.normalize(this) == Type.normalize(other)

  def hasKnownSize: Boolean = this match {
    case Type.Null | Type.Ptr   => true
    case _: Type.RefKind        => false
    case Type.ArrayValue(ty, _) => ty.hasKnownSize
    case Type.StructValue(tys)  => tys.forall(_.hasKnownSize)
    case _                      => true
  }

  /** A textual representation of `this`. */
  final def show: String = nir.Show(this)

  /** The mangled representation of `this`. */
  final def mangle: String = nir.Mangle(this)

}

object Type {

  /** The type of an aggregate or primitive value. */
  sealed abstract class ValueKind extends Type with Product

  /** A primitive value type.
   *
   *  @param width
   *    The bit width of the type's instances.
   */
  sealed abstract class PrimitiveKind(val width: Int) extends ValueKind

  /** The type of an integer. */
  sealed trait I extends ValueKind {

    /** `true` iff instances of this type are signed. */
    val signed: Boolean

  }

  /** The type of a fixed-size integer.
   *
   *  @param width
   *    The bit width of the type's instances.
   *  @param signed
   *    `true` iff the type's instances are signed.
   */
  sealed abstract class FixedSizeI(width: Int, val signed: Boolean)
      extends PrimitiveKind(width)
      with I

  /** The type of a floating-point number.
   *
   *  @param width
   *    The bit width of the type's instances.
   */
  sealed abstract class F(width: Int) extends PrimitiveKind(width)

  /** The type of pointers. */
  case object Ptr extends ValueKind

  /** The type of Boolean values. */
  case object Bool extends PrimitiveKind(1)

  /** The type of a value suitable to represent the size of a container. */
  case object Size extends ValueKind with I {
    val signed = true
  }

  /** The type of a 16-bit unsigned integer. */
  case object Char extends FixedSizeI(16, signed = false)

  /** The type of a 8-bit signed integer. */
  case object Byte extends FixedSizeI(8, signed = true)

  /** The type of a 16-bit signed integer. */
  case object Short extends FixedSizeI(16, signed = true)

  /** The type of a 32-bit signed integer. */
  case object Int extends FixedSizeI(32, signed = true)

  /** The type of a 64-bit signed integer. */
  case object Long extends FixedSizeI(64, signed = true)

  /** The type of a 128-bit signed integer. */
  case object Int128 extends FixedSizeI(128, signed = true)

  /** The type of a 32-bit IEEE 754 single-precision float. */
  case object Float extends F(32)

  /** The type of a 64-bit IEEE 754 single-precision float. */
  case object Double extends F(64)

  /** The type of an aggregate. */
  sealed abstract class AggregateKind extends ValueKind

  /** The type of a homogeneous collection of data members. */
  final case class ArrayValue(ty: Type, n: Int) extends AggregateKind

  /** The type of a heterogeneous collection of data members. */
  final case class StructValue(tys: Seq[Type]) extends AggregateKind

  /** A reference type. */
  sealed abstract class RefKind extends Type with Product {

    /** The identifier of the class corresponding to this type. */
    final def className: Global.Top = this match {
      case Type.Null     => Rt.BoxedNull.name
      case Type.Unit     => Rt.BoxedUnit.name
      case a: Type.Array => toArrayClass(a.ty)
      case r: Type.Ref   => r.name
    }

    /** `true` iff the referenced type is exactly the type denoted by `this`.
     *
     *  Given an instance `r` of `RefKind` denoting a reference to some time
     *  `T`, `r.isExact` holds iff the referenced type is exactly `T` and not a
     *  subtype thereof. The optimizer may be able to compute the exact variant
     *  of an arbitrary reference after it has replaced a virtual call.
     */
    final def isExact: Boolean = this match {
      case Type.Null     => true
      case Type.Unit     => true
      case _: Type.Array => true
      case r: Type.Ref   => r.exact
    }

    /** `true` iff instances of this type are nullable. */
    final def isNullable: Boolean = this match {
      case Type.Null     => true
      case Type.Unit     => false
      case a: Type.Array => a.nullable
      case r: Type.Ref   => r.nullable
    }

  }

  /** The null reference type. */
  case object Null extends RefKind

  /** The unit type. */
  case object Unit extends RefKind

  /** The type of an array reference.
   *
   *  An `Array` is a reference to `scala.Array[T]`. It contains a header
   *  followed by a tail allocated buffer, which typically sit on the heap. That
   *  is unlike `ArrayValue`, which corresponds to LLVM's fixed-size array type.
   */
  final case class Array(ty: Type, nullable: Boolean = true) extends RefKind

  /** The type of a reference. */
  final case class Ref(
      name: Global.Top,
      exact: Boolean = false,
      nullable: Boolean = true
  ) extends RefKind

  /** Second-class types. */
  sealed abstract class SpecialKind extends Type with Product
  case object Vararg extends SpecialKind
  case object Nothing extends SpecialKind
  case object Virtual extends SpecialKind
  final case class Var(ty: Type) extends SpecialKind
  final case class Function(args: Seq[Type], ret: Type) extends SpecialKind

  object unsigned {
    val Size = Type.Ref(Global.Top("scala.scalanative.unsigned.USize"))
    val Byte = Type.Ref(Global.Top("scala.scalanative.unsigned.UByte"))
    val Short = Type.Ref(Global.Top("scala.scalanative.unsigned.UShort"))
    val Int = Type.Ref(Global.Top("scala.scalanative.unsigned.UInt"))
    val Long = Type.Ref(Global.Top("scala.scalanative.unsigned.ULong"))

    val values: Set[nir.Type] = Set(Size, Byte, Short, Int, Long)
  }
  private val unsignedBoxesTo = Seq[(Type, Type)](
    unsigned.Size -> Type.Size,
    unsigned.Byte -> Type.Byte,
    unsigned.Short -> Type.Short,
    unsigned.Int -> Type.Int,
    unsigned.Long -> Type.Long
  )

  val boxesTo: Seq[(Type, Type)] = unsignedBoxesTo ++ Seq(
    Type.Ref(Global.Top("scala.scalanative.unsafe.CArray")) -> Type.Ptr,
    Type.Ref(Global.Top("scala.scalanative.unsafe.CVarArgList")) -> Type.Ptr,
    Type.Ref(Global.Top("scala.scalanative.unsafe.Ptr")) -> Type.Ptr,
    Type.Ref(Global.Top("java.lang.Boolean")) -> Type.Bool,
    Type.Ref(Global.Top("java.lang.Character")) -> Type.Char,
    Type.Ref(Global.Top("scala.scalanative.unsafe.Size")) -> Type.Size,
    Type.Ref(Global.Top("java.lang.Byte")) -> Type.Byte,
    Type.Ref(Global.Top("java.lang.Short")) -> Type.Short,
    Type.Ref(Global.Top("java.lang.Integer")) -> Type.Int,
    Type.Ref(Global.Top("java.lang.Long")) -> Type.Long,
    Type.Ref(Global.Top("java.lang.Float")) -> Type.Float,
    Type.Ref(Global.Top("java.lang.Double")) -> Type.Double
  ) ++ 0.until(22).map { n =>
    Type.Ref(Global.Top(s"scala.scalanative.unsafe.CFuncPtr$n")) -> Type.Ptr
  }

  val unbox = boxesTo.toMap

  val box = boxesTo.map { case (l, r) => (r, l) }.toMap

  val boxClasses = unbox.keys.map {
    case ty: Type.Ref =>
      ty.name
    case _ =>
      unreachable
  }.toSeq

  private[scalanative] def isBoxOf(primitiveType: Type)(boxType: Type) =
    unbox
      .get(normalize(boxType))
      .contains(primitiveType)
  def isPtrBox(ty: Type): Boolean = isBoxOf(Type.Ptr)(ty)
  def isPtrType(ty: Type): Boolean =
    ty == Type.Ptr || ty.isInstanceOf[Type.RefKind]
  def isSizeBox(ty: Type): Boolean = isBoxOf(Type.Size)(ty)
  def isUnsignedType(ty: Type): Boolean =
    unsigned.values.contains(normalize(ty))

  /** SMI-style tagged-pointer boxing.
   *
   *  Single source of truth for the tagged-pointer encoding used to box
   *  `Boolean`/`Byte`/`Short`/`Char`/`Int`/`Float` inline into the pointer
   *  word itself on 64-bit targets, instead of allocating a real
   *  `java.lang.X` heap object. Consumed by `codegen.Lower` (box/unbox,
   *  virtual dispatch, `isInstanceOf`/`asInstanceOf`) and mirrored (by
   *  value, not by reference - different compilation universe) in the
   *  runtime-side helpers under `nativelib` and in the GC's `Marker.c`.
   *
   *  Word layout (64-bit, MSB-first):
   *  {{{
   *  bit 63      : tag           1 = tagged immediate, 0 = real pointer
   *  bits 58-62  : discriminant  5 bits, 9 of 32 values used currently
   *  bits 0-57   : payload       stored unshifted/right-justified - decoding
   *                a fixed-width primitive (e.g. Int) is a plain truncating
   *                cast to that width, no shift needed
   *  }}}
   *
   *  Tag lives at the *top* of the word, deliberately disjoint from
   *  `PtrTag` below, which uses the *bottom* 3 bits of a real (8-byte
   *  aligned) pointer - the two schemes never collide, so a blind bit-test
   *  on an arbitrary `AnyRef` can tell "Smi" from "real pointer or
   *  PtrTag-tagged pointer" from bit 63 alone, no type context needed.
   *
   *  Encode: `tagged = (payloadBits & <type's own width mask>) |
   *  (discriminant << DiscriminantShift) | TagMask`. Decode: `discriminant =
   *  (tagged >>> DiscriminantShift) & DiscriminantMask`; `payloadBits` is
   *  just a truncating cast of `tagged` to the primitive's own width (no
   *  shift) - sign-extending types (Byte/Short/Int) get the sign back for
   *  free from the cast, unsigned-width types (Char + the 3 unsigned box
   *  types) additionally mask to their width since a narrowing cast alone
   *  doesn't clear high bits for those.
   */
  object Smi {
    // Bit positions/widths - single source of truth for the encoding.
    final val TagBit: Int = 63
    final val TagMask: Long = 1L << TagBit
    final val DiscriminantBits: Int = 5
    final val DiscriminantShift: Int = TagBit - DiscriminantBits // 58
    final val DiscriminantMask: Long = (1L << DiscriminantBits) - 1L // 0x1F
    // Mask over the payload region (bits 0-57): protects the discriminant
    // and tag bits above it from a sign-extended negative payload (e.g. a
    // negative Byte/Short/Int widened to Long) leaking upward on encode.
    final val PayloadMask: Long = (1L << DiscriminantShift) - 1L

    // Discriminant values. 9 of 32 possible values used today; 9-31 remain
    // reserved for further follow-ups (Double - see design doc for why it
    // does not fit this scheme as-is). UByte/UShort/UInt added here: they
    // fit trivially (unsigned, so decode is a logical zero-extend/mask,
    // same shape as Char - never sign-extended). ULong/USize are excluded,
    // same reasoning that excludes Long/Double: both are 64-bit-wide, no
    // room left for tag+discriminant bits without a NaN-boxing-style
    // redesign.
    final val BooleanDiscriminant: Int = 0
    final val ByteDiscriminant: Int = 1
    final val ShortDiscriminant: Int = 2
    final val CharDiscriminant: Int = 3
    final val IntDiscriminant: Int = 4
    final val FloatDiscriminant: Int = 5
    final val UByteDiscriminant: Int = 6
    final val UShortDiscriminant: Int = 7
    final val UIntDiscriminant: Int = 8

    /** The 9 box reference types eligible for tagged-pointer boxing
     *  (`java.lang.X` plus Scala Native's own unsigned wrapper types),
     *  together with their fixed discriminant value.
     */
    val discriminantOfBox: Map[Type, Int] = Map(
      Type.Ref(Global.Top("java.lang.Boolean")) -> BooleanDiscriminant,
      Type.Ref(Global.Top("java.lang.Byte")) -> ByteDiscriminant,
      Type.Ref(Global.Top("java.lang.Short")) -> ShortDiscriminant,
      Type.Ref(Global.Top("java.lang.Character")) -> CharDiscriminant,
      Type.Ref(Global.Top("java.lang.Integer")) -> IntDiscriminant,
      Type.Ref(Global.Top("java.lang.Float")) -> FloatDiscriminant,
      unsigned.Byte -> UByteDiscriminant,
      unsigned.Short -> UShortDiscriminant,
      unsigned.Int -> UIntDiscriminant
    )

    /** Same, keyed by the corresponding primitive representation type
     *  (`Type.Bool`, ..., or - for the 3 unsigned types, which share their
     *  underlying primitive representation type with their signed
     *  counterpart - the primitive type paired with `isUnsignedBoxType`).
     */
    val discriminantOfPrimitive: Map[Type, Int] = Map(
      Type.Bool -> BooleanDiscriminant,
      Type.Byte -> ByteDiscriminant,
      Type.Short -> ShortDiscriminant,
      Type.Char -> CharDiscriminant,
      Type.Int -> IntDiscriminant,
      Type.Float -> FloatDiscriminant
    )

    /** Discriminant for the 3 unsigned box types, keyed by box type (not by
     *  primitive type: `UByte`/`Byte`, `UShort`/`Short`, `UInt`/`Int` all
     *  share the same underlying primitive representation type, so a
     *  primitive-type-keyed map can't distinguish "boxing a `Byte`" from
     *  "boxing a `UByte`" the way `discriminantOfPrimitive` does for the
     *  other 6 - `Lower.scala`'s `genBoxOp`/`genUnboxOp` already dispatch
     *  on the concrete box type `ty` for `Op.Box`/`Op.Unbox`, not on the
     *  primitive type, precisely to allow this.
     */
    val discriminantOfUnsignedBox: Map[Type, Int] = Map(
      unsigned.Byte -> UByteDiscriminant,
      unsigned.Short -> UShortDiscriminant,
      unsigned.Int -> UIntDiscriminant
    )

    val eligibleBoxTypes: Set[Type] = discriminantOfBox.keySet
    val eligiblePrimitiveTypes: Set[Type] = discriminantOfPrimitive.keySet
    val eligibleUnsignedBoxTypes: Set[Type] = discriminantOfUnsignedBox.keySet

    /** Is `ty` one of the 9 box reference types eligible for tagged-pointer
     *  boxing? (`ty` is normalized first, so `exact`/`nullable` flags on
     *  `Type.Ref` don't matter.)
     */
    def isEligibleBoxType(ty: Type): Boolean =
      discriminantOfBox.contains(normalize(ty))

    /** Is `ty` one of the 6 primitive types
     *  (`Boolean`/`Byte`/`Short`/`Char`/`Int`/`Float`) eligible for
     *  tagged-pointer boxing? Note this does NOT cover the 3 unsigned
     *  types' primitive representations (`Type.Byte`/`Type.Short`/
     *  `Type.Int`) - those are ambiguous with the signed types' own
     *  primitives, so callers boxing/unboxing a value of unsigned-box type
     *  must branch on `isEligibleUnsignedBoxType`/`discriminantOfBoxType`
     *  using the concrete box type instead, exactly as `genBoxOp`/
     *  `genUnboxOp` already do.
     */
    def isEligiblePrimitiveType(ty: Type): Boolean =
      discriminantOfPrimitive.contains(ty)

    /** Is `ty` one of the 3 unsigned box types (`UByte`/`UShort`/`UInt`)
     *  eligible for tagged-pointer boxing?
     */
    def isEligibleUnsignedBoxType(ty: Type): Boolean =
      discriminantOfUnsignedBox.contains(normalize(ty))

    def discriminantOfBoxType(ty: Type): Option[Int] =
      discriminantOfBox.get(normalize(ty))
  }

  /** Low-3-bit pointer-kind tagging, orthogonal to `Smi` above (`Smi`'s tag
   *  lives at bit 63 of the word; this scheme lives at bits 0-2 - a single
   *  word can never satisfy both, so a blind `TagBit`-then-`PtrTag.Mask`
   *  check tells the three cases apart with no type context: bit 63 set =>
   *  Smi; bit 63 clear and low 3 bits all zero => real (8-byte aligned)
   *  pointer; bit 63 clear and low 3 bits non-zero => `PtrTag`).
   *
   *  Exploits the same alignment fact `Smi` avoids relying on: a real,
   *  untagged heap/native pointer is always 8-byte aligned, so its low 3
   *  bits are always zero. Overwriting just those 3 (otherwise-wasted) bits
   *  with a small kind tag needs no shift at all - the payload *is* the
   *  original pointer value, bits 3-63 untouched.
   *
   *  Word layout: `tagged = rawptr | kind` (kind in bits 0-2, rawptr's own
   *  low 3 bits are 0 going in, so `|` is exact - no information lost).
   *  Decode: `rawptr = tagged & ~Mask`.
   *
   *  Currently only `Ptr[T]` (kind 1) is wired up end to end - kinds 2-7
   *  are reserved for future boxed reference-ish types whose payload is
   *  itself pointer-shaped/aligned (`Some`, `Right`, `Success`, ...).
   */
  object PtrTag {
    final val Bits: Int = 3
    final val Mask: Long = (1L << Bits) - 1L // 0x7

    final val RealPointer: Int = 0
    final val PtrDiscriminant: Int = 1
    // 2-7 reserved for future boxed reference kinds.

    val discriminantOfBox: Map[Type, Int] = Map(
      Type.Ref(Global.Top("scala.scalanative.unsafe.Ptr")) -> PtrDiscriminant
    )

    def isEligibleBoxType(ty: Type): Boolean =
      discriminantOfBox.contains(normalize(ty))

    def discriminantOfBoxType(ty: Type): Option[Int] =
      discriminantOfBox.get(normalize(ty))
  }

  object NothingType {
    def unapply(v: nir.Type): Option[nir.Type] =
      if (isNothing(v)) Some(v) else None
  }
  def isNothing(ty: Type): Boolean = ty match {
    case nir.Type.Nothing         => true
    case nir.Type.Ref(name, _, _) => name == nir.Rt.RuntimeNothing.name
    case _                        => false
  }
  object NullType {
    def unapply(v: nir.Type): Option[nir.Type] =
      if (isNull(v)) Some(v) else None
  }
  def isNull(ty: Type): Boolean = ty match {
    case nir.Type.Null            => true
    case nir.Type.Ref(name, _, _) => name == nir.Rt.RuntimeNull.name
    case _                        => false
  }

  def normalize(ty: Type): Type = ty match {
    case ArrayValue(ty, n)          => ArrayValue(normalize(ty), n)
    case StructValue(tys)           => StructValue(tys.map(normalize))
    case Array(ty, nullable)        => Array(normalize(ty))
    case Ref(name, exact, nullable) => Ref(name)
    case Var(ty)                    => Var(normalize(ty))
    case Function(args, ret) => Function(args.map(normalize), normalize(ret))
    case other               => other
  }

  val typeToArray = Map[Type, Global.Top](
    Type.Bool -> Global.Top("scala.scalanative.runtime.BooleanArray"),
    Type.Char -> Global.Top("scala.scalanative.runtime.CharArray"),
    Type.Byte -> Global.Top("scala.scalanative.runtime.ByteArray"),
    Type.Short -> Global.Top("scala.scalanative.runtime.ShortArray"),
    Type.Int -> Global.Top("scala.scalanative.runtime.IntArray"),
    Type.Long -> Global.Top("scala.scalanative.runtime.LongArray"),
    Type.Float -> Global.Top("scala.scalanative.runtime.FloatArray"),
    Type.Double -> Global.Top("scala.scalanative.runtime.DoubleArray"),
    Rt.Object -> Global.Top("scala.scalanative.runtime.ObjectArray")
  )
  val arrayToType: Map[Global.Top, Type] =
    typeToArray.map { case (k, v) => (v, k) } ++ Map(
      Global.Top("scala.scalanative.runtime.BlobArray") -> Type.Byte
    )
  def toArrayClass(ty: Type): Global.Top = ty match {
    case _ if typeToArray.contains(ty) =>
      typeToArray(ty)
    case _ =>
      typeToArray(Rt.Object)
  }
  def fromArrayClass(name: Global.Top): Option[Type] =
    arrayToType.get(name)
  def isArray(clsTy: Type.Ref): Boolean =
    isArray(clsTy.name)
  def isArray(clsName: Global.Top): Boolean =
    arrayToType.contains(clsName)

  def typeToName(tpe: Type): Global.Top = tpe match {
    case Rt.BoxedUnit => Global.Top("scala.scalanative.runtime.PrimitiveUnit")
    case Bool   => Global.Top("scala.scalanative.runtime.PrimitiveBoolean")
    case Char   => Global.Top("scala.scalanative.runtime.PrimitiveChar")
    case Byte   => Global.Top("scala.scalanative.runtime.PrimitiveByte")
    case Short  => Global.Top("scala.scalanative.runtime.PrimitiveShort")
    case Int    => Global.Top("scala.scalanative.runtime.PrimitiveInt")
    case Long   => Global.Top("scala.scalanative.runtime.PrimitiveLong")
    case Float  => Global.Top("scala.scalanative.runtime.PrimitiveFloat")
    case Double => Global.Top("scala.scalanative.runtime.PrimitiveDouble")
    case Ref(name, _, _)    => name
    case Array(tpe, _)      => toArrayClass(tpe)
    case ArrayValue(tpe, _) => toArrayClass(tpe)
    case Function(args, _)  => Global.Top(s"scala.Function${args.length}")
    case _                  =>
      throw new Exception(s"typeToName: unexpected type ${tpe.show}")
  }

}
