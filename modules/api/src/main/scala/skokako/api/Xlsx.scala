package skokako.api

import org.apache.poi.openxml4j.opc.{OPCPackage, PackageAccess}
import org.apache.poi.openxml4j.util.ZipSecureFile
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.util.CellReference
import org.apache.poi.util.XMLHelper
import org.apache.poi.xssf.eventusermodel.{ReadOnlySharedStringsTable, XSSFReader, XSSFSheetXMLHandler}
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler.SheetContentsHandler
import org.apache.poi.xssf.streaming.SXSSFWorkbook
import org.apache.poi.xssf.usermodel.XSSFComment
import org.xml.sax.InputSource
import skokako.core.ErrorCode

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import scala.collection.mutable.ArrayBuffer
import scala.util.Using
import scala.util.control.NoStackTrace

/**
 * Excel（.xlsx）の読み書き. 読むのは最初のシートだけ. セルは表示される文字のまま読む.
 * 読むときは、シートを流しながら（SAX）読み、行・列の数が上限を超えたら、そこでやめる（全体をメモリに展開しない）.
 * zip の展開は、1 つの部品の大きさと圧縮の比率に上限を置く（よく縮む XML で展開後のメモリを使い切らせない）.
 * どちらも時間がかかるので、呼ぶ側で IO.blocking に入れ、同時に動く数を絞る.
 */
object Xlsx {

  /** 展開した 1 つの部品（シート・共有の文字列など）の大きさの上限. */
  private val MaxEntrySize = 64L * 1024 * 1024

  ZipSecureFile.setMaxEntrySize(MaxEntrySize)
  ZipSecureFile.setMinInflateRatio(0.01)

  /** xlsx の先頭（zip の署名）. */
  def looksLike(bytes: Array[Byte]): Boolean =
    bytes.length > 4 && bytes(0) == 'P' && bytes(1) == 'K' && bytes(2) == 3 && bytes(3) == 4

  private final class Stop(val code: ErrorCode) extends RuntimeException with NoStackTrace

  /** 行を集める. 中身のある行が maxRows を超えたら（見出しの 1 行は別）、列が maxCols を超えたら、やめる. */
  private final class Collector(maxRows: Int, maxCols: Int) extends SheetContentsHandler {
    private val rows = List.newBuilder[List[String]]
    private var cur = ArrayBuffer.empty[String]
    private var filled = 0
    def result: List[List[String]] = rows.result()
    def startRow(rowNum: Int): Unit = cur = ArrayBuffer.empty[String]
    def endRow(rowNum: Int): Unit = {
      val r = cur.toList
      if r.exists(_.trim.nonEmpty) then {
        filled += 1
        if filled > maxRows + 1 then throw new Stop(ErrorCode.ImportTooManyRows)
      }
      rows += r
    }
    def cell(ref: String, value: String, comment: XSSFComment): Unit = {
      val col = Option(ref).map(r => new CellReference(r).getCol.toInt).getOrElse(cur.size)
      if col >= maxCols then throw new Stop(ErrorCode.ImportTooManyColumns)
      while cur.size < col do cur += ""
      cur += Option(value).getOrElse("")
    }
  }

  /** 読めなければ ImportFileInvalid、行・列が多すぎれば ImportTooManyRows・ImportTooManyColumns. */
  def read(bytes: Array[Byte], maxRows: Int, maxCols: Int): Either[ErrorCode, List[List[String]]] = {
    // ファイルから開くと、zip の部品を必要になったときに 1 つずつ展開する（ストリームから開くと全部をメモリに読む）
    val tmp = Files.createTempFile("skokako-import-", ".xlsx")
    try {
      Files.write(tmp, bytes)
      val pkg = OPCPackage.open(tmp.toFile, PackageAccess.READ)
      // 読むだけで開いたものは close ではなく revert で閉じる（close は保存しようとする）
      try {
        val reader = new XSSFReader(pkg)
        val sheets = reader.getSheetsData
        if !sheets.hasNext then Right(Nil)
        else {
          val strings = new ReadOnlySharedStringsTable(pkg)
          val styles = reader.getStylesTable
          Using.resource(sheets.next()) { in =>
            val rows = new Collector(maxRows, maxCols)
            val parser = XMLHelper.newXMLReader()
            parser.setContentHandler(new XSSFSheetXMLHandler(styles, null, strings, rows, new DataFormatter(), false))
            parser.parse(new InputSource(in))
            Right(rows.result)
          }
        }
      } finally pkg.revert()
    } catch {
      case s: Stop => Left(s.code)
      case e: Exception => Left(ErrorCode.ImportFileInvalid)
    } finally Files.deleteIfExists(tmp)
  }

  /** 書き出す（流しながら書く SXSSF. メモリに置くのは直近の行だけ）. */
  def write(sheetName: String, rows: List[List[String]]): Array[Byte] = {
    val wb = new SXSSFWorkbook(200)
    try {
      val sheet = wb.createSheet(sheetName)
      val bold = wb.createCellStyle()
      val font = wb.createFont()
      font.setBold(true)
      bold.setFont(font)
      val wrap = wb.createCellStyle()
      wrap.setWrapText(true)
      sheet.createFreezePane(0, 1)
      rows.iterator.zipWithIndex.foreach { case (r, i) =>
        val row = sheet.createRow(i)
        r.iterator.zipWithIndex.foreach { case (v, j) =>
          val c = row.createCell(j)
          c.setCellValue(v.take(32767)) // Excel のセルの上限
          c.setCellStyle(if i == 0 then bold else wrap)
        }
      }
      val out = new ByteArrayOutputStream()
      wb.write(out)
      out.toByteArray
    } finally {
      wb.close() // 書き出しに使った一時ファイルも消す
    }
  }
}
