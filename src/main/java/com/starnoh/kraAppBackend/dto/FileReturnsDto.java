package com.starnoh.kraAppBackend.dto;

public class FileReturnsDto {
    private String taxPayerPIN;
    private String year;

    public String getTaxPayerPIN() {
        return taxPayerPIN;
    }

    public void setTaxPayerPIN(String taxPayerPIN) {
        this.taxPayerPIN = taxPayerPIN;
    }

    public String getYear() {
        return year;
    }

    public void setYear(String year) {
        this.year = year;
    }
}
