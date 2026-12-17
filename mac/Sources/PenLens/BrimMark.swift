import SwiftUI

extension IconData {
    static let mac: [String: IconData] = [
        "ic_brim": .init(viewport: 24, shapes: [
            .init(d: "M 16 10.5 C 16 14.09 13.09 17 9.5 17 C 5.91 17 3 14.09 3 10.5 C 3 6.91 5.91 4 9.5 4 C 13.09 4 16 6.91 16 10.5 Z",
                  fill: nil, stroke: 0xFF4D5361, width: 1.7, roundCap: false, roundJoin: false),
            .init(d: "M 15 14.75 L 19.5 19 L 21 21.5 L 18.5 20 L 14.25 15.5",
                  fill: nil, stroke: 0xFF4D5361, width: 1.7, roundCap: true, roundJoin: true),
            .init(d: "M 10.25 10.5 C 12.75 10.5 12.75 7 10.25 7 L 7.75 7 L 7.75 14 L 10.25 14 C 13.25 14 13.25 10.5 10.25 10.5 Z M 10.25 10.5 L 7.75 10.5",
                  fill: nil, stroke: 0xFF4D5361, width: 1.7, roundCap: true, roundJoin: true),
            .init(d: "M 19.25 1.75 C 19.7 3.85 20.15 4.3 22.25 4.75 C 20.15 5.2 19.7 5.65 19.25 7.75 C 18.8 5.65 18.35 5.2 16.25 4.75 C 18.35 4.3 18.8 3.85 19.25 1.75 Z",
                  fill: 0xFF4D5361, stroke: nil, width: 0, roundCap: false, roundJoin: false),
        ]),
        "ic_message_circle_plus": .init(viewport: 24, shapes: [
            .init(d: "M 7.9 20 C 11.843 22.023 16.672 20.874 19.282 17.292 C 21.892 13.71 21.505 8.762 18.372 5.628 C 15.238 2.495 10.29 2.108 6.708 4.718 C 3.126 7.328 1.977 12.157 4 16.1 L 2 22 Z", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 8 12 L 16 12", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 12 8 L 12 16", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
        ]),
        "ic_ellipsis": .init(viewport: 24, shapes: [
            .init(d: "M 4 12 C 4 12.552 4.448 13 5 13 C 5.552 13 6 12.552 6 12 C 6 11.448 5.552 11 5 11 C 4.448 11 4 11.448 4 12", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 11 12 C 11 12.552 11.448 13 12 13 C 12.552 13 13 12.552 13 12 C 13 11.448 12.552 11 12 11 C 11.448 11 11 11.448 11 12", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 18 12 C 18 12.552 18.448 13 19 13 C 19.552 13 20 12.552 20 12 C 20 11.448 19.552 11 19 11 C 18.448 11 18 11.448 18 12", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
        ]),
        "ic_cpu": .init(viewport: 24, shapes: [
            .init(d: "M 6 4 L 18 4 C 19.105 4 20 4.895 20 6 L 20 18 C 20 19.105 19.105 20 18 20 L 6 20 C 4.895 20 4 19.105 4 18 L 4 6 C 4 4.895 4.895 4 6 4 Z", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 10 9 L 14 9 C 14.552 9 15 9.448 15 10 L 15 14 C 15 14.552 14.552 15 14 15 L 10 15 C 9.448 15 9 14.552 9 14 L 9 10 C 9 9.448 9.448 9 10 9 Z", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 15 2 L 15 4", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 15 20 L 15 22", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 2 15 L 4 15", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 2 9 L 4 9", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 20 15 L 22 15", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 20 9 L 22 9", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 9 2 L 9 4", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
            .init(d: "M 9 20 L 9 22", fill: nil, stroke: 0xFF4D5361, width: 1.8, roundCap: true, roundJoin: true),
        ]),
    ]

    static func named(_ name: String) -> IconData? { all[name] ?? mac[name] }
}

struct BrimMark: View {
    var size: CGFloat = 24
    var tint: Color = Pal.brim
    var body: some View { Icon(name: "ic_brim", size: size, tint: tint) }
}
