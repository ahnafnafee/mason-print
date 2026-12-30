package dev.ahnafnafee.masonprint.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

// Paths from lucide-static 1.97.0. See app/src/main/assets/licenses/lucide.txt.
internal object Lucide {
    val ArrowLeft by lazy {
        icon(
            "ArrowLeft",
            "m12 19-7-7 7-7",
            "M19 12H5",
            autoMirror = true,
        )
    }

    val ArrowRight by lazy {
        icon(
            "ArrowRight",
            "M5 12h14",
            "m12 5 7 7-7 7",
            autoMirror = true,
        )
    }

    val Ban by lazy {
        icon(
            "Ban",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M4.929 4.929 19.07 19.071",
        )
    }

    val Blend by lazy {
        icon(
            "Blend",
            "M8 9a7 7 0 1 0 14 0a7 7 0 1 0 -14 0Z",
            "M2 15a7 7 0 1 0 14 0a7 7 0 1 0 -14 0Z",
        )
    }

    val BriefcaseBusiness by lazy {
        icon(
            "BriefcaseBusiness",
            "M12 12h.01",
            "M16 6V4a2 2 0 0 0-2-2h-4a2 2 0 0 0-2 2v2",
            "M22 13a18.15 18.15 0 0 1-20 0",
            "M4 6H20a2 2 0 0 1 2 2V18a2 2 0 0 1 -2 2H4a2 2 0 0 1 -2 -2V8a2 2 0 0 1 2 -2Z",
        )
    }

    val Bug by lazy {
        icon(
            "Bug",
            "M12 20v-9",
            "M14 7a4 4 0 0 1 4 4v3a6 6 0 0 1-12 0v-3a4 4 0 0 1 4-4z",
            "M14.12 3.88 16 2",
            "M21 21a4 4 0 0 0-3.81-4",
            "M21 5a4 4 0 0 1-3.55 3.97",
            "M22 13h-4",
            "M3 21a4 4 0 0 1 3.81-4",
            "M3 5a4 4 0 0 0 3.55 3.97",
            "M6 13H2",
            "m8 2 1.88 1.88",
            "M9 7.13V6a3 3 0 1 1 6 0v1.13",
        )
    }

    val Calculator by lazy {
        icon(
            "Calculator",
            "M6 2H18a2 2 0 0 1 2 2V20a2 2 0 0 1 -2 2H6a2 2 0 0 1 -2 -2V4a2 2 0 0 1 2 -2Z",
            "M8 6L16 6",
            "M16 14L16 18",
            "M16 10h.01",
            "M12 10h.01",
            "M8 10h.01",
            "M12 14h.01",
            "M8 14h.01",
            "M12 18h.01",
            "M8 18h.01",
        )
    }

    val CheckCheck by lazy {
        icon(
            "CheckCheck",
            "M18 6 7 17l-5-5",
            "m22 10-7.5 7.5L13 16",
        )
    }

    val ChevronDown by lazy {
        icon(
            "ChevronDown",
            "m6 9 6 6 6-6",
        )
    }

    val ChevronRight by lazy {
        icon(
            "ChevronRight",
            "m9 18 6-6-6-6",
            autoMirror = true,
        )
    }

    val CircleAlert by lazy {
        icon(
            "CircleAlert",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M12 8L12 12",
            "M12 16L12.01 16",
        )
    }

    val CircleCheck by lazy {
        icon(
            "CircleCheck",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "m16 9-5.5 5.5L8 12",
        )
    }

    val CircleHelp by lazy {
        icon(
            "CircleHelp",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M9 9.5a3 2.5 0 0 1 6 0c0 2-2 2-3 3.5",
            "M12 17h.01",
        )
    }

    val CircleUserRound by lazy {
        icon(
            "CircleUserRound",
            "M17.925 20.056a6 6 0 0 0-11.851.001",
            "M8 11a4 4 0 1 0 8 0a4 4 0 1 0 -8 0Z",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
        )
    }

    val Clock by lazy {
        icon(
            "Clock",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M12 6v6l4 2",
        )
    }

    val CloudOff by lazy {
        icon(
            "CloudOff",
            "M10.94 5.274A7 7 0 0 1 15.71 10h1.79a4.5 4.5 0 0 1 4.222 6.057",
            "M18.796 18.81A4.5 4.5 0 0 1 17.5 19H9A7 7 0 0 1 5.79 5.78",
            "m2 2 20 20",
        )
    }

    val Contrast by lazy {
        icon(
            "Contrast",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M12 18a6 6 0 0 0 0-12z",
        )
    }

    val Copy by lazy {
        icon(
            "Copy",
            "M10 8H20a2 2 0 0 1 2 2V20a2 2 0 0 1 -2 2H10a2 2 0 0 1 -2 -2V10a2 2 0 0 1 2 -2Z",
            "M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2",
        )
    }

    val Delete by lazy {
        icon(
            "Delete",
            "M10 5a2 2 0 0 0-1.344.519l-6.328 5.74a1 1 0 0 0 0 1.481l6.328 5.741A2 2 0 0 0 10 19h10a2 2 0 0 0 2-2V7a2 2 0 0 0-2-2z",
            "m12 9 6 6",
            "m18 9-6 6",
            autoMirror = true,
        )
    }

    val EllipsisVertical by lazy {
        icon(
            "EllipsisVertical",
            "M11 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M11 5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M11 19a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
        )
    }

    val Eye by lazy {
        icon(
            "Eye",
            "M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0",
            "M9 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z",
        )
    }

    val EyeOff by lazy {
        icon(
            "EyeOff",
            "M10.733 5.076a10.744 10.744 0 0 1 11.205 6.575 1 1 0 0 1 0 .696 10.8 10.8 0 0 1-1.444 2.49",
            "M14.084 14.158a3 3 0 0 1-4.242-4.242",
            "M17.479 17.499a10.75 10.75 0 0 1-15.417-5.151 1 1 0 0 1 0-.696 10.75 10.75 0 0 1 4.446-5.143",
            "m2 2 20 20",
        )
    }

    val FileText by lazy {
        icon(
            "FileText",
            "M6 22a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h8a2.4 2.4 0 0 1 1.704.706l3.588 3.588A2.4 2.4 0 0 1 20 8v12a2 2 0 0 1-2 2z",
            "M14 2v5a1 1 0 0 0 1 1h5",
            "M10 9H8",
            "M16 13H8",
            "M16 17H8",
        )
    }

    val FileUp by lazy {
        icon(
            "FileUp",
            "M6 22a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h8a2.4 2.4 0 0 1 1.704.706l3.588 3.588A2.4 2.4 0 0 1 20 8v12a2 2 0 0 1-2 2z",
            "M14 2v5a1 1 0 0 0 1 1h5",
            "M12 12v6",
            "m15 15-3-3-3 3",
        )
    }

    val Flashlight by lazy {
        icon(
            "Flashlight",
            "M12 13v1",
            "M17 2a1 1 0 0 1 1 1v4a3 3 0 0 1-.6 1.8l-.6.8A4 4 0 0 0 16 12v8a2 2 0 0 1-2 2h-4a2 2 0 0 1-2-2v-8a4 4 0 0 0-.8-2.4l-.6-.8A3 3 0 0 1 6 7V3a1 1 0 0 1 1-1z",
            "M6 6h12",
        )
    }

    val FlashlightOff by lazy {
        icon(
            "FlashlightOff",
            "M11.652 6H18",
            "M12 13v1",
            "M16 16v4a2 2 0 0 1-2 2h-4a2 2 0 0 1-2-2v-8a4 4 0 0 0-.8-2.4l-.6-.8A3 3 0 0 1 6 7V6",
            "m2 2 20 20",
            "M7.649 2H17a1 1 0 0 1 1 1v4a3 3 0 0 1-.6 1.8l-.6.8a4 4 0 0 0-.55 1.007",
        )
    }

    val Globe by lazy {
        icon(
            "Globe",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20",
            "M2 12h20",
        )
    }

    val History by lazy {
        icon(
            "History",
            "M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8",
            "M3 3v5h5",
            "M12 7v5l4 2",
        )
    }

    val Inbox by lazy {
        icon(
            "Inbox",
            "M22 12 16 12 14 15 10 15 8 12 2 12",
            "M5.45 5.11 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.45-6.89A2 2 0 0 0 16.76 4H7.24a2 2 0 0 0-1.79 1.11",
        )
    }

    val Info by lazy {
        icon(
            "Info",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M12 16v-4",
            "M12 8h.01",
        )
    }

    val Layers2 by lazy {
        icon(
            "Layers2",
            "M13 13.74a2 2 0 0 1-2 0L2.5 8.87a1 1 0 0 1 0-1.74L11 2.26a2 2 0 0 1 2 0l8.5 4.87a1 1 0 0 1 0 1.74z",
            "m20 14.285 1.5.845a1 1 0 0 1 0 1.74L13 21.74a2 2 0 0 1-2 0l-8.5-4.87a1 1 0 0 1 0-1.74l1.5-.845",
        )
    }

    val LayoutGrid by lazy {
        icon(
            "LayoutGrid",
            "M4 3H9a1 1 0 0 1 1 1V9a1 1 0 0 1 -1 1H4a1 1 0 0 1 -1 -1V4a1 1 0 0 1 1 -1Z",
            "M15 3H20a1 1 0 0 1 1 1V9a1 1 0 0 1 -1 1H15a1 1 0 0 1 -1 -1V4a1 1 0 0 1 1 -1Z",
            "M15 14H20a1 1 0 0 1 1 1V20a1 1 0 0 1 -1 1H15a1 1 0 0 1 -1 -1V15a1 1 0 0 1 1 -1Z",
            "M4 14H9a1 1 0 0 1 1 1V20a1 1 0 0 1 -1 1H4a1 1 0 0 1 -1 -1V15a1 1 0 0 1 1 -1Z",
        )
    }

    val ListFilter by lazy {
        icon(
            "ListFilter",
            "M2 5h20",
            "M6 12h12",
            "M9 19h6",
        )
    }

    val Lock by lazy {
        icon(
            "Lock",
            "M5 11H19a2 2 0 0 1 2 2V20a2 2 0 0 1 -2 2H5a2 2 0 0 1 -2 -2V13a2 2 0 0 1 2 -2Z",
            "M7 11V7a5 5 0 0 1 10 0v4",
        )
    }

    val LogOut by lazy {
        icon(
            "LogOut",
            "m16 17 5-5-5-5",
            "M21 12H9",
            "M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4",
            autoMirror = true,
        )
    }

    val Minus by lazy {
        icon(
            "Minus",
            "M5 12h14",
        )
    }

    val Palette by lazy {
        icon(
            "Palette",
            "M12 22a1 1 0 0 1 0-20 10 9 0 0 1 10 9 5 5 0 0 1-5 5h-2.25a1.75 1.75 0 0 0-1.4 2.8l.3.4a1.75 1.75 0 0 1-1.4 2.8z",
            "M13 6.5a0.5 0.5 0 1 0 1 0a0.5 0.5 0 1 0 -1 0Z",
            "M17 10.5a0.5 0.5 0 1 0 1 0a0.5 0.5 0 1 0 -1 0Z",
            "M6 12.5a0.5 0.5 0 1 0 1 0a0.5 0.5 0 1 0 -1 0Z",
            "M8 7.5a0.5 0.5 0 1 0 1 0a0.5 0.5 0 1 0 -1 0Z",
        )
    }

    val PiggyBank by lazy {
        icon(
            "PiggyBank",
            "M11 17h3v2a1 1 0 0 0 1 1h2a1 1 0 0 0 1-1v-3a3.16 3.16 0 0 0 2-2h1a1 1 0 0 0 1-1v-2a1 1 0 0 0-1-1h-1a5 5 0 0 0-2-4V3a4 4 0 0 0-3.2 1.6l-.3.4H11a6 6 0 0 0-6 6v1a5 5 0 0 0 2 4v3a1 1 0 0 0 1 1h2a1 1 0 0 0 1-1z",
            "M16 10h.01",
            "M2 8v1a2 2 0 0 0 2 2h1",
        )
    }

    val Plus by lazy {
        icon(
            "Plus",
            "M5 12h14",
            "M12 5v14",
        )
    }

    val Printer by lazy {
        icon(
            "Printer",
            "M6 18H4a2 2 0 0 1-2-2v-5a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v5a2 2 0 0 1-2 2h-2",
            "M6 9V3a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v6",
            "M7 14H17a1 1 0 0 1 1 1V21a1 1 0 0 1 -1 1H7a1 1 0 0 1 -1 -1V15a1 1 0 0 1 1 -1Z",
        )
    }

    val PrinterX by lazy {
        icon(
            "PrinterX",
            "M12.531 22H7a1 1 0 0 1-1-1v-6a1 1 0 0 1 1-1h6.377",
            "m16.5 16.5 5 5",
            "m16.5 21.5 5-5",
            "M6 18H4a2 2 0 0 1-2-2v-5a2 2 0 0 1 2-2h16a2 2 0 0 1 2 2v1.5",
            "M6 9V3a1 1 0 0 1 1-1h10a1 1 0 0 1 1 1v6",
        )
    }

    val ReceiptText by lazy {
        icon(
            "ReceiptText",
            "M13 16H8",
            "M14 8H8",
            "M16 12H8",
            "M4 3a1 1 0 0 1 1-1 1.3 1.3 0 0 1 .7.2l.933.6a1.3 1.3 0 0 0 1.4 0l.934-.6a1.3 1.3 0 0 1 1.4 0l.933.6a1.3 1.3 0 0 0 1.4 0l.933-.6a1.3 1.3 0 0 1 1.4 0l.934.6a1.3 1.3 0 0 0 1.4 0l.933-.6A1.3 1.3 0 0 1 19 2a1 1 0 0 1 1 1v18a1 1 0 0 1-1 1 1.3 1.3 0 0 1-.7-.2l-.933-.6a1.3 1.3 0 0 0-1.4 0l-.934.6a1.3 1.3 0 0 1-1.4 0l-.933-.6a1.3 1.3 0 0 0-1.4 0l-.933.6a1.3 1.3 0 0 1-1.4 0l-.934-.6a1.3 1.3 0 0 0-1.4 0l-.933.6a1.3 1.3 0 0 1-.7.2 1 1 0 0 1-1-1z",
        )
    }

    val RefreshCw by lazy {
        icon(
            "RefreshCw",
            "M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8",
            "M21 3v5h-5",
            "M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16",
            "M8 16H3v5",
        )
    }

    val ScanQrCode by lazy {
        icon(
            "ScanQrCode",
            "M17 12v4a1 1 0 0 1-1 1h-4",
            "M17 3h2a2 2 0 0 1 2 2v2",
            "M17 8V7",
            "M21 17v2a2 2 0 0 1-2 2h-2",
            "M3 7V5a2 2 0 0 1 2-2h2",
            "M7 17h.01",
            "M7 21H5a2 2 0 0 1-2-2v-2",
            "M8 7H11a1 1 0 0 1 1 1V11a1 1 0 0 1 -1 1H8a1 1 0 0 1 -1 -1V8a1 1 0 0 1 1 -1Z",
        )
    }

    val Search by lazy {
        icon(
            "Search",
            "m21 21-4.34-4.34",
            "M3 11a8 8 0 1 0 16 0a8 8 0 1 0 -16 0Z",
        )
    }

    val Settings by lazy {
        icon(
            "Settings",
            "M9.671 4.136a2.34 2.34 0 0 1 4.659 0 2.34 2.34 0 0 0 3.319 1.915 2.34 2.34 0 0 1 2.33 4.033 2.34 2.34 0 0 0 0 3.831 2.34 2.34 0 0 1-2.33 4.033 2.34 2.34 0 0 0-3.319 1.915 2.34 2.34 0 0 1-4.659 0 2.34 2.34 0 0 0-3.32-1.915 2.34 2.34 0 0 1-2.33-4.033 2.34 2.34 0 0 0 0-3.831A2.34 2.34 0 0 1 6.35 6.051a2.34 2.34 0 0 0 3.319-1.915",
            "M9 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z",
        )
    }

    val SlidersHorizontal by lazy {
        icon(
            "SlidersHorizontal",
            "M10 5H3",
            "M12 19H3",
            "M14 3v4",
            "M16 17v4",
            "M21 12h-9",
            "M21 19h-5",
            "M21 5h-7",
            "M8 10v4",
            "M8 12H3",
        )
    }

    val Star by lazy {
        icon(
            "Star",
            "M11.525 2.295a.53.53 0 0 1 .95 0l2.31 4.679a2.12 2.12 0 0 0 1.595 1.16l5.166.756a.53.53 0 0 1 .294.904l-3.736 3.638a2.12 2.12 0 0 0-.611 1.878l.882 5.14a.53.53 0 0 1-.771.56l-4.618-2.428a2.12 2.12 0 0 0-1.973 0L6.396 21.01a.53.53 0 0 1-.77-.56l.881-5.139a2.12 2.12 0 0 0-.611-1.879L2.16 9.795a.53.53 0 0 1 .294-.906l5.165-.755a2.12 2.12 0 0 0 1.597-1.16z",
        )
    }

    val Trash2 by lazy {
        icon(
            "Trash2",
            "M10 11v6",
            "M14 11v6",
            "M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6",
            "M3 6h18",
            "M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2",
        )
    }

    val TriangleAlert by lazy {
        icon(
            "TriangleAlert",
            "m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3",
            "M12 9v4",
            "M12 17h.01",
        )
    }

    val Wallet by lazy {
        icon(
            "Wallet",
            "M19 7V4a1 1 0 0 0-1-1H5a2 2 0 0 0 0 4h15a1 1 0 0 1 1 1v4h-3a2 2 0 0 0 0 4h3a1 1 0 0 0 1-1v-2a1 1 0 0 0-1-1",
            "M3 5v14a2 2 0 0 0 2 2h15a1 1 0 0 0 1-1v-4",
        )
    }

    val X by lazy {
        icon(
            "X",
            "M18 6 6 18",
            "m6 6 12 12",
        )
    }

    val StarFilled by lazy {
        icon("StarFilled", "M11.525 2.295a.53.53 0 0 1 .95 0l2.31 4.679a2.12 2.12 0 0 0 1.595 1.16l5.166.756a.53.53 0 0 1 .294.904l-3.736 3.638a2.12 2.12 0 0 0-.611 1.878l.882 5.14a.53.53 0 0 1-.771.56l-4.618-2.428a2.12 2.12 0 0 0-1.973 0L6.396 21.01a.53.53 0 0 1-.77-.56l.881-5.139a2.12 2.12 0 0 0-.611-1.879L2.16 9.795a.53.53 0 0 1 .294-.906l5.165-.755a2.12 2.12 0 0 0 1.597-1.16z", filled = true)
    }

    private fun icon(
        name: String,
        vararg paths: String,
        autoMirror: Boolean = false,
        filled: Boolean = false,
    ): ImageVector = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f, autoMirror = autoMirror).apply {
        val ink = SolidColor(Color.Black)
        for (path in paths) {
            addPath(
                pathData = PathParser().parsePathString(path).toNodes(),
                fill = ink.takeIf { filled },
                stroke = ink,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
    }.build()
}
