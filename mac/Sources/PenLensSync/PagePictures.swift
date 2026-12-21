import AppKit
import PDFKit

public enum PagePictures {
    public static let pdfPageLimit = 100

    public struct Problem: Error, Equatable { public let message: String }

    public static func fit(picture: CGFloat, page: CGFloat) -> CGRect {
        let picture = max(picture, 0.0001), page = max(page, 0.0001)
        let w = picture >= page ? 1 : picture / page, h = picture >= page ? page / picture : 1
        return CGRect(x: (1 - w) / 2, y: (1 - h) / 2, width: w, height: h)
    }

    public static func renderPDF(_ url: URL, limit: Int = pdfPageLimit) -> Result<[Data], Problem> {
        guard let document = PDFDocument(url: url) else { return .failure(Problem(message: "PDF를 열지 못했어요.")) }
        if document.isLocked { return .failure(Problem(message: "암호로 잠긴 PDF는 넣을 수 없어요.")) }
        guard document.pageCount > 0 else { return .failure(Problem(message: "PDF에 페이지가 없어요.")) }
        guard document.pageCount <= limit else { return .failure(Problem(message: "\(limit)페이지가 넘는 PDF는 넣을 수 없어요.")) }
        var pages: [Data] = []
        for index in 0..<document.pageCount {
            guard let page = document.page(at: index) else { continue }
            let box = page.bounds(for: .mediaBox)
            let size = page.rotation % 180 != 0 ? CGSize(width: box.height, height: box.width) : box.size
            guard size.width > 0, size.height > 0 else { continue }
            let pixels = CGSize(width: 1800, height: min(7200, (1800 * size.height / size.width).rounded()))
            let image = page.thumbnail(of: pixels, for: .mediaBox)
            guard let tiff = image.tiffRepresentation, let rep = NSBitmapImageRep(data: tiff),
                  let jpeg = rep.representation(using: .jpeg, properties: [.compressionFactor: 0.85]) else { continue }
            pages.append(jpeg)
        }
        return pages.isEmpty ? .failure(Problem(message: "PDF 페이지를 그리지 못했어요.")) : .success(pages)
    }
}
