package com.ridex.pricing.model;

import com.ridex.shared.money.Money;
import com.ridex.pricing.enums.FareLineType;

public record FareLine(FareLineType type, String label, Money amount, int sortOrder) {
}
