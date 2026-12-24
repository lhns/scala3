// Flat class names over 240 characters are shortened with an MD5 of the whole name (`NameOps.compactify`), which
// every build must compute as the published compiler does. The non-ASCII letters sit in the hashed part.
object LongNames:
  object OuterObjectWithARatherLongAndDescriptiveNameNumberOne:
    object MiddleObjectWithARatherLongAndDescriptiveNameNumberTwo:
      object InnerObjectWithNonAsciiLettersÅéßλЖ中InItsDescriptiveNameNumberThree:
        object DeeperObjectWithARatherLongAndDescriptiveNameNumberFour:
          class InnermostClassWithARatherLongAndDescriptiveNameNumberFive(val x: Int):
            def twice: Int = x * 2
          def make: InnermostClassWithARatherLongAndDescriptiveNameNumberFive =
            new InnermostClassWithARatherLongAndDescriptiveNameNumberFive(21)

  def use: Int =
    OuterObjectWithARatherLongAndDescriptiveNameNumberOne.MiddleObjectWithARatherLongAndDescriptiveNameNumberTwo
      .InnerObjectWithNonAsciiLettersÅéßλЖ中InItsDescriptiveNameNumberThree
      .DeeperObjectWithARatherLongAndDescriptiveNameNumberFour.make.twice
