package skokako.api

import org.apache.poi.ss.usermodel.{DataFormatter, WorkbookFactory}
import org.apache.poi.xssf.usermodel.XSSFWorkbook

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}

/** Excel（.xlsx）の読み書き. 読むのは最初のシートだけ. セルは表示される文字のまま読む. */
object Xlsx {

  /** xlsx の先頭（zip の署名）. */
  def looksLike(bytes: Array[Byte]): Boolean =
    bytes.length > 4 && bytes(0) == 'P' && bytes(1) == 'K' && bytes(2) == 3 && bytes(3) == 4

  def read(bytes: Array[Byte], maxRows: Int): Try[List[List[String]]] =
    Try(Using.resource(WorkbookFactory.create(new ByteArrayInputStream(bytes))) { wb =>
      val fmt = new DataFormatter()
      val sheet = wb.getSheetAt(0)
      sheet.iterator().asScala.take(maxRows + 1).map { row =>
        val last = math.max(row.getLastCellNum.toInt, 0)
        (0 until last).map(i => Option(row.getCell(i)).fold("")(c => fmt.formatCellValue(c))).toList
      }.toList
    })

  def write(sheetName: String, rows: List[List[String]]): Array[Byte] =
    Using.resource(new XSSFWorkbook()) { wb =>
      val sheet = wb.createSheet(sheetName)
      val bold = wb.createCellStyle()
      val font = wb.createFont()
      font.setBold(true)
      bold.setFont(font)
      val wrap = wb.createCellStyle()
      wrap.setWrapText(true)
      rows.zipWithIndex.foreach { case (r, i) =>
        val row = sheet.createRow(i)
        r.zipWithIndex.foreach { case (v, j) =>
          val c = row.createCell(j)
          c.setCellValue(v.take(32767)) // Excel のセルの上限
          c.setCellStyle(if i == 0 then bold else wrap)
        }
      }
      sheet.createFreezePane(0, 1)
      val out = new ByteArrayOutputStream()
      wb.write(out)
      out.toByteArray
    }
}
