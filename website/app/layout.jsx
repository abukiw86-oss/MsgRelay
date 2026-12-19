import "./globals.css";
import { Sora, Inter } from "next/font/google";

const sora = Sora({
  subsets: ["latin"],
  weight: ["400", "600", "700", "800"],
  variable: "--font-sora",
  display: "swap",
});

const inter = Inter({
  subsets: ["latin"],
  variable: "--font-inter",
  display: "swap",
});

export const metadata = {
  metadataBase: new URL("https://github.com/abukiw86-oss/MsgRelay"),
  title: "Message on Telegram — SMS & OTP relay to your Telegram chat",
  description:
    "Privacy-focused, zero-storage Android app that forwards your incoming SMS and OTPs to Telegram in real time. Download the latest release, star the repo, or report an issue.",
  icons: { icon: "/logo.png" },
  openGraph: {
    title: "Message on Telegram — SMS & OTP relay",
    description:
      "Your messages. Your privacy. Your control. Zero-storage SMS → Telegram relay for Android.",
    type: "website",
    images: ["/logo.png"],
  },
  twitter: {
    card: "summary_large_image",
    title: "Message on Telegram — SMS & OTP relay",
    description:
      "Privacy-focused, zero-storage Android app that forwards your incoming SMS and OTPs to Telegram in real time.",
  },
};

export const viewport = {
  themeColor: "#6750a4",
};

export default function RootLayout({ children }) {
  return (
    <html lang="en" className={`${sora.variable} ${inter.variable}`}>
      <body>
        {/* Animated background — fixed behind all content */}
        <div className="bg-decor" aria-hidden="true">
          <div className="blob blob-1" />
          <div className="blob blob-2" />
          <div className="blob blob-3" />
          <div className="grid-overlay" />
        </div>
        {children}
      </body>
    </html>
  );
}
