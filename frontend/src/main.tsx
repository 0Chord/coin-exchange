import "pretendard/dist/web/variable/pretendardvariable-dynamic-subset.css";
import "./styles.css";
import { createRoot } from "react-dom/client";
import { MarketPage } from "./MarketPage";

createRoot(document.getElementById("root")!).render(<MarketPage />);
